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

import me.ahoo.wow.manifest.ContractShapes.Shape

/**
 * The rows of what the Manifest's generation reads of Wow's JSON, each with the shape ([Shape]) it produces: the
 * serializers and property writers the mappers build, the annotation classes its rules read, and the packages its walks
 * treat as no application's. The compiler keeps its own rows (`JacksonAnnotationKinds`, `JacksonLeafTypes` in
 * `wow-compiler`); `ContractShapesInventoryTest` holds the two to one vocabulary and to each other.
 */
internal object WrittenShapes {
    /** The platform's packages, whose classes are no application's: Kotlin's and the JDK's. */
    val PLATFORM_PACKAGES: List<String> = listOf("java.", "javax.", "kotlin.")

    /** Whether [type] is an application's class: not a primitive, array, or platform package class. */
    fun isOwn(type: Class<*>): Boolean =
        !type.isArray && !type.isPrimitive && PLATFORM_PACKAGES.none { type.name.startsWith(it) }

    /** The packages a walk of what a mapper writes or reads does not enter: the platform's and Jackson 3's own. */
    val UNWALKED_PACKAGES: List<String> = PLATFORM_PACKAGES + "tools.jackson."

    /** The base class of Jackson 2's trees, which Wow's JSON, Jackson 3's, writes as a bean, not as the JSON it holds. */
    const val JACKSON_2_TREE: String = "com.fasterxml.jackson.databind.JsonNode"

    /**
     * The shapes no serializer's class tells, and no annotation these rules read: the mappers write them through a
     * bean's writers, in state no class name shows (a written name, a suppression of a null, an object id's writer, a
     * writer's views, a filter's id, a reference left out). A judge of what is written reads that state.
     */
    val UNCLASSED: Set<Shape> = setOf(
        Shape.RENAME,
        Shape.INCLUSION,
        Shape.OBJECT_IDENTITY,
        Shape.VIEW,
        Shape.FILTER,
        Shape.MANAGED_REFERENCE,
    )

    private const val ANNOTATION = "com.fasterxml.jackson.annotation."
    private const val DATABIND = "tools.jackson.databind.annotation."
    private const val SER = "tools.jackson.databind.ser."
    private const val TYPE_SER = "tools.jackson.databind.jsontype.impl."
    private const val JAVA_TIME = "tools.jackson.databind.ext.javatime.ser."
    private const val KOTLIN = "tools.jackson.module.kotlin."

    /**
     * The annotation classes the rules of the Manifest's generation read, with the shapes they read each for: none for
     * one that changes neither a name nor the shape (Jackson's mark of its annotation classes, a bundle of others, a
     * reader's setting, how a value class is read). Of `@JsonDeserialize`, the check of a value class that does not read
     * back names the class's own; its `as`, `builder`, deserializer and converter are otherwise read through the
     * introspector (the class a value is read as, its builder, how it is read).
     */
    val ANNOTATIONS: Map<String, Set<Shape>> = mapOf(
        "${ANNOTATION}JacksonAnnotation" to emptySet(),
        "${ANNOTATION}JacksonAnnotationsInside" to emptySet(),
        // A class's words, and a property's: what a schema says beside the shape.
        "${ANNOTATION}JsonClassDescription" to emptySet(),
        "${ANNOTATION}JsonPropertyDescription" to emptySet(),
        // Says how a value class is read, not what is written: read by the check of one that does not read back.
        "${ANNOTATION}JsonCreator" to emptySet(),
        "${ANNOTATION}JsonFormat" to setOf(Shape.SCALAR, Shape.ENUM, Shape.SHAPE_FORMAT),
        // Read through the introspector (DescribedClass), as the ignorals Jackson finds: the code names them as the
        // outer classes of the values it reads (JsonIgnoreProperties.Value), which the inventory's scan finds.
        "${ANNOTATION}JsonIgnoreProperties" to setOf(Shape.IGNORAL),
        // The model's inclusion of a property (WrittenModel) is the writer's JsonInclude.Include: an unclassed shape,
        // read from the writer's state, named as the outer class of the value the walk reads.
        "${ANNOTATION}JsonInclude" to emptySet(),
        "${ANNOTATION}JsonIncludeProperties" to setOf(Shape.IGNORAL),
        "${ANNOTATION}JsonKey" to setOf(Shape.CONTAINER),
        "${ANNOTATION}JsonProperty" to setOf(Shape.ACCESS),
        "${ANNOTATION}JsonRawValue" to setOf(Shape.VALUE),
        "${ANNOTATION}JsonSubTypes" to setOf(Shape.UNION),
        "${ANNOTATION}JsonTypeInfo" to setOf(Shape.UNION),
        "${ANNOTATION}JsonTypeName" to setOf(Shape.UNION),
        "${ANNOTATION}JsonUnwrapped" to setOf(Shape.UNWRAPPED),
        "${ANNOTATION}JsonValue" to setOf(Shape.VALUE),
        "${DATABIND}JsonAppend" to setOf(Shape.OPEN_OBJECT),
        // As JsonCreator is.
        "${DATABIND}JsonDeserialize" to emptySet(),
        "${DATABIND}JsonSerialize" to setOf(Shape.VALUE),
    )

    /**
     * The serializers, the property writers and the type serializers Wow's mappers build, by class name, with the
     * shape each writes: the rows the H7 probe met (#7812). A judge of what is written reads a node by its
     * serializer's class where no public method tells (an any-getter, a tree, a value class, a converter); a class
     * without a row is of an [Shape.UNKNOWN] shape.
     */
    val SERIALIZERS: Map<String, Shape> = mapOf(
        // Beans.
        "${SER}BeanSerializer" to Shape.BEAN,
        "${SER}UnrolledBeanSerializer" to Shape.BEAN,
        "${SER}impl.TypeWrappedSerializer" to Shape.UNION,
        "${SER}bean.BeanAsArraySerializer" to Shape.SHAPE_FORMAT,
        "${SER}bean.UnwrappingBeanSerializer" to Shape.UNWRAPPED,
        // Property writers.
        "${SER}BeanPropertyWriter" to Shape.BEAN,
        "${SER}AnyGetterWriter" to Shape.OPEN_OBJECT,
        "${SER}bean.UnwrappingBeanPropertyWriter" to Shape.UNWRAPPED,
        "${SER}impl.AttributePropertyWriter" to Shape.OPEN_OBJECT,
        // Type serializers.
        "${TYPE_SER}AsPropertyTypeSerializer" to Shape.UNION,
        "${TYPE_SER}AsExistingPropertyTypeSerializer" to Shape.UNION,
        "${TYPE_SER}AsExternalTypeSerializer" to Shape.UNION,
        "${TYPE_SER}AsWrapperTypeSerializer" to Shape.UNION,
        "${TYPE_SER}AsArrayTypeSerializer" to Shape.UNION,
        "${TYPE_SER}AsDeductionTypeSerializer" to Shape.UNION,
        // Enumerations and values.
        "${SER}jdk.EnumSerializer" to Shape.ENUM,
        "${SER}jackson.JsonValueSerializer" to Shape.VALUE,
        "${SER}jackson.RawSerializer" to Shape.VALUE,
        // A converter's: a value class, the Kotlin module's (kotlin.time.Duration's too, which Wow describes as a scalar).
        "${SER}std.StdConvertingSerializer" to Shape.VALUE,
        "${SER}jackson.JacksonSerializableSerializer" to Shape.TREE,
        "${SER}impl.UnknownSerializer" to Shape.UNKNOWN,
        // Containers and references.
        "${SER}jdk.CollectionSerializer" to Shape.CONTAINER,
        "${SER}jdk.IndexedListSerializer" to Shape.CONTAINER,
        "${SER}jdk.IterableSerializer" to Shape.CONTAINER,
        "${SER}jdk.StringCollectionSerializer" to Shape.CONTAINER,
        "${SER}jdk.IndexedStringListSerializer" to Shape.CONTAINER,
        // Wow's ObjectArraySerializer subclass preserving BeanProperty and generic element types (#11200).
        "me.ahoo.wow.spi.json.ObjectArrayWriters\$Writer" to Shape.CONTAINER,
        "${SER}jdk.StringArraySerializer" to Shape.CONTAINER,
        // A primitive array, by its own serializer: a JSON array of its element (a char[], text, is refused elsewhere).
        "${SER}jdk.JDKArraySerializers\$BooleanArraySerializer" to Shape.CONTAINER,
        "${SER}jdk.JDKArraySerializers\$ShortArraySerializer" to Shape.CONTAINER,
        "${SER}jdk.JDKArraySerializers\$IntArraySerializer" to Shape.CONTAINER,
        "${SER}jdk.JDKArraySerializers\$LongArraySerializer" to Shape.CONTAINER,
        "${SER}jdk.JDKArraySerializers\$FloatArraySerializer" to Shape.CONTAINER,
        "${SER}jdk.JDKArraySerializers\$DoubleArraySerializer" to Shape.CONTAINER,
        // A property declared an EnumSet: a JSON array of its enumeration's constants.
        "${SER}jdk.EnumSetSerializer" to Shape.CONTAINER,
        "${SER}jdk.MapSerializer" to Shape.CONTAINER,
        "${SER}jdk.AtomicReferenceSerializer" to Shape.REFERENCE,
        "tools.jackson.databind.ext.jdk8.Jdk8OptionalSerializer" to Shape.REFERENCE,
        // Scalars.
        "tools.jackson.databind.ext.jdk8.OptionalIntSerializer" to Shape.SCALAR,
        "tools.jackson.databind.ext.jdk8.OptionalLongSerializer" to Shape.SCALAR,
        "tools.jackson.databind.ext.jdk8.OptionalDoubleSerializer" to Shape.SCALAR,
        "${SER}jdk.StringSerializer" to Shape.SCALAR,
        // Text by toString: a character, a period, a zone offset.
        "${SER}std.ToStringSerializer" to Shape.SCALAR,
        "${SER}jdk.BooleanSerializer" to Shape.SCALAR,
        "${SER}jdk.ByteArraySerializer" to Shape.SCALAR,
        "${SER}jdk.JDKStringLikeSerializer" to Shape.SCALAR,
        "${SER}jdk.UUIDSerializer" to Shape.SCALAR,
        "${SER}jdk.NumberSerializer" to Shape.SCALAR,
        // Wow's own of a BigDecimal: a number, one of negative scale as its digits (#10418).
        "me.ahoo.wow.spi.json.WholeDecimals\$Writer" to Shape.SCALAR,
        "${SER}jdk.NumberSerializers\$IntegerSerializer" to Shape.SCALAR,
        "${SER}jdk.NumberSerializers\$IntLikeSerializer" to Shape.SCALAR,
        "${SER}jdk.NumberSerializers\$ShortSerializer" to Shape.SCALAR,
        "${SER}jdk.NumberSerializers\$LongSerializer" to Shape.SCALAR,
        "${SER}jdk.NumberSerializers\$FloatSerializer" to Shape.SCALAR,
        "${SER}jdk.NumberSerializers\$DoubleSerializer" to Shape.SCALAR,
        "${SER}jdk.JavaUtilDateSerializer" to Shape.SCALAR,
        "${SER}jdk.JavaUtilCalendarSerializer" to Shape.SCALAR,
        "${SER}jdk.TimeZoneSerializer" to Shape.SCALAR,
        "${JAVA_TIME}DurationSerializer" to Shape.SCALAR,
        "${JAVA_TIME}InstantSerializer" to Shape.SCALAR,
        "${JAVA_TIME}LocalDateSerializer" to Shape.SCALAR,
        "${JAVA_TIME}LocalDateTimeSerializer" to Shape.SCALAR,
        "${JAVA_TIME}LocalTimeSerializer" to Shape.SCALAR,
        "${JAVA_TIME}MonthDaySerializer" to Shape.SCALAR,
        "${JAVA_TIME}OffsetDateTimeSerializer" to Shape.SCALAR,
        "${JAVA_TIME}OffsetTimeSerializer" to Shape.SCALAR,
        "${JAVA_TIME}YearMonthSerializer" to Shape.SCALAR,
        "${JAVA_TIME}YearSerializer" to Shape.SCALAR,
        "${JAVA_TIME}ZoneIdSerializer" to Shape.SCALAR,
        "${JAVA_TIME}ZonedDateTimeSerializer" to Shape.SCALAR,
        "${KOTLIN}UByteSerializer" to Shape.SCALAR,
        "${KOTLIN}UShortSerializer" to Shape.SCALAR,
        "${KOTLIN}UIntSerializer" to Shape.SCALAR,
        "${KOTLIN}ULongSerializer" to Shape.SCALAR,
    )
}
