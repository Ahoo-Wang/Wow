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

package me.ahoo.wow.manifest

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The closed table of the shapes a contract type's JSON takes: what Wow's JSON mappers write of a state, an
 * event, a command or a service route's body, one [Shape] per kind of node, and what produces each: an annotation
 * ([ANNOTATIONS]), a supertype ([LEAF_SUPERTYPES], [WOW_WRITTEN]) or a serializer and a property writer the mappers
 * build ([SERIALIZERS]). The compiler (`wow-compiler`), the Manifest's generation (`manifest-tools`) and their tests
 * read it, so a classification is written once.
 *
 * It records what each site decides today; a [Shape]'s [Verdict] is the one the contract decided for it, and nothing
 * here enforces it yet. `ContractShapesInventoryTest` (in `manifest-tools`) holds the table closed both ways: every class of these
 * kinds that Wow's code or Jackson's jars name has a row, and every shape is produced by a row a fixture meets.
 */
@InternalWowApi
object ContractShapes {
    /** What the contract does with a [Shape]: describes it, asks its schema of the module, or refuses it. */
    @InternalWowApi
    enum class Verdict {
        /** Described from what the mappers write. */
        SUPPORTED,

        /** The module declares its schema (`wow { schemaOverrides }`) and answers for it. */
        DECLARED,

        /** Refused at build time, naming the class, the path and the way out. */
        REFUSED,
    }

    /** A kind of node of what Wow's JSON writes, with the [verdict] the contract gives it. */
    @InternalWowApi
    enum class Shape(val verdict: Verdict) {
        /** A bean, its properties written by getters or fields. */
        BEAN(Verdict.SUPPORTED),

        /** A written name other than the declared one: `@JsonProperty`, a naming strategy, a JVM name. */
        RENAME(Verdict.SUPPORTED),

        /** The set of properties written: `@JsonIgnore`, `@JsonIgnoreProperties`, `@JsonIncludeProperties`, ... */
        IGNORAL(Verdict.SUPPORTED),

        /** Whether a value is written at all: `@JsonInclude`'s fixed values (a `CUSTOM` filter is refused). */
        INCLUSION(Verdict.SUPPORTED),

        /** A property written only, or read only (`access`). */
        ACCESS(Verdict.SUPPORTED),

        /** A scalar Wow describes (`WireTypes.SCALARS` in `manifest-tools`). */
        SCALAR(Verdict.SUPPORTED),

        /** An enumeration's values: constant names, `@JsonProperty`, a scalar `@JsonValue`, `@EnumNaming`. */
        ENUM(Verdict.SUPPORTED),

        /** An array, a collection, a map whose keys can be described. */
        CONTAINER(Verdict.SUPPORTED),

        /** A reference (`Optional`, `AtomicReference`), written as its referent or as null. */
        REFERENCE(Verdict.SUPPORTED),

        /** A polymorphic value with a type id: its subtypes listed, or sealed. */
        UNION(Verdict.SUPPORTED),

        /** A bean member written in its owner's place (`@JsonUnwrapped`). */
        UNWRAPPED(Verdict.SUPPORTED),

        /** An object open to names of its own: an any-getter, `@JsonAppend`. */
        OPEN_OBJECT(Verdict.SUPPORTED),

        /** Jackson 3's tree (`JsonNode`). */
        TREE(Verdict.SUPPORTED),

        /** A value written by a member or a serializer of its own: `@JsonValue`, a value class, a converter. */
        VALUE(Verdict.DECLARED),

        /** A value written as its id: `@JsonIdentityInfo`, `@JsonIdentityReference`. */
        OBJECT_IDENTITY(Verdict.REFUSED),

        /** A property written in some views only (`@JsonView`). */
        VIEW(Verdict.REFUSED),

        /** Properties a filter chooses (`@JsonFilter`). */
        FILTER(Verdict.REFUSED),

        /** A pair of references, one side never written (`@JsonManagedReference`, `@JsonBackReference`). */
        MANAGED_REFERENCE(Verdict.REFUSED),

        /** A bean written in another shape (`@JsonFormat(shape = ARRAY)` on a bean or a property). */
        SHAPE_FORMAT(Verdict.REFUSED),

        /** Anything the table holds no row of: refused until it is classed. */
        UNKNOWN(Verdict.REFUSED),
    }

    /**
     * What an annotation does to the query paths the compiler names below a class, as the compiler reads it. The
     * compiler cannot ask Jackson: it reads symbols before the classes exist. So a path continues into a class only
     * when the compiler can tell it is a plain bean whose written names it knows, and an annotation it does not read, on
     * the class, a supertype or a member, ends the path. Fewer constants is a loss a query makes up with the path's
     * text; a constant Jackson writes no path for stops the build.
     *
     * What no annotation of the class shows is not the compiler's to know: a mix-in a mapper registers for the class,
     * or a serializer a module registers for its type. A constant below such a class names a path Jackson does not
     * write, and the Manifest's generation stops on it (`StateQueryFields`), naming the class and the remedy that
     * changes nothing Jackson writes or reads: `wow { queryLeaves.add("<the class>") }`.
     */
    @InternalWowApi
    enum class AnnotationKind {
        /** The compiler reads it where it stands: a name, an ignoral, an any-getter, the alternatives a type lists. */
        READ,

        /** It changes neither a written name nor the shape: a description, an order, a reader's setting. */
        NEUTRAL,

        /** On a member, it changes how the member's value is written: the member's path ends at the member. */
        VALUE,

        /** On a member, it hides or renames the member as the compiler cannot tell: no constant names it. */
        SKIP,

        /** The class it stands on, or whose member it marks, is no plain bean: no path continues into it. */
        LEAF,
    }

    /**
     * An annotation's row: the [shapes] it produces (none for one that changes neither a name nor the shape: a
     * description, an order, a reader's setting), and the compiler's [AnnotationKind] [onClass], where the class or one
     * of its supertypes carries it, and [onMember], where a property, its field, getter, setter or constructor
     * parameter, or a function carries it; [why] says what Jackson does with it. On a class anything but
     * [AnnotationKind.READ] and [AnnotationKind.NEUTRAL] is a leaf to the compiler.
     */
    @InternalWowApi
    data class AnnotationRow(
        val shapes: Set<Shape>,
        val onClass: AnnotationKind,
        val onMember: AnnotationKind,
        val why: String,
    )

    /** The packages whose annotations Jackson 3 reads: one of theirs without a row is a leaf ([annotation]). */
    val JACKSON_PACKAGES: List<String> = listOf("com.fasterxml.jackson.annotation", "tools.jackson.databind.annotation")

    private val READ = AnnotationKind.READ
    private val NEUTRAL = AnnotationKind.NEUTRAL
    private val VALUE = AnnotationKind.VALUE
    private val SKIP = AnnotationKind.SKIP
    private val LEAF = AnnotationKind.LEAF

    private const val ANNOTATION = "com.fasterxml.jackson.annotation."
    private const val DATABIND = "tools.jackson.databind.annotation."

    private fun row(onClass: AnnotationKind, onMember: AnnotationKind, why: String, vararg shapes: Shape) =
        AnnotationRow(shapes.toSet(), onClass, onMember, why)

    /**
     * Every annotation Wow's JSON mappers honour, by the annotation class's qualified name: every annotation class of
     * Jackson's packages ([JACKSON_PACKAGES]); every other annotation class the code of `jackson-databind` and
     * `jackson-module-kotlin` names, which their introspectors read (`java.beans.Transient` and
     * `java.beans.ConstructorProperties`, databind's JavaBeans helper; `kotlin.Metadata` and `kotlin.jvm.JvmInline`,
     * the Kotlin module); and the Kotlin annotations that change the JVM members Jackson collects, which no mapper reads
     * as annotations (`kotlin.jvm.JvmField`, `kotlin.jvm.Transient`, Java's `transient` too, which the compiler reads
     * as a modifier, `kotlin.jvm.JvmName` and `kotlin.jvm.JvmSynthetic` on an accessor).
     */
    val ANNOTATIONS: Map<String, AnnotationRow> = mapOf(
        "${ANNOTATION}JacksonAnnotation" to row(NEUTRAL, NEUTRAL, "marks Jackson's own annotation classes"),
        "${ANNOTATION}JacksonAnnotationsInside" to
            row(READ, READ, "a bundle: its annotations count where it stands, each by its own row"),
        "${ANNOTATION}JacksonInject" to row(NEUTRAL, NEUTRAL, "a value the reader injects"),
        "${ANNOTATION}JsonAlias" to row(NEUTRAL, NEUTRAL, "names the reader accepts"),
        "${ANNOTATION}JsonAnyGetter" to
            row(READ, READ, "an any-getter's entries in its property's place (#7761)", Shape.OPEN_OBJECT),
        "${ANNOTATION}JsonAnySetter" to
            row(NEUTRAL, SKIP, "the reader's catch-all; a field of it is not written", Shape.OPEN_OBJECT),
        // Jackson 2.22's (springdoc's Jackson): a view applied to the value; a leaf, as before it had a row.
        "${ANNOTATION}JsonApplyView" to row(LEAF, LEAF, "a view applied to the property's value", Shape.VIEW),
        "${ANNOTATION}JsonAutoDetect" to row(LEAF, LEAF, "changes which members are written", Shape.IGNORAL),
        "${ANNOTATION}JsonBackReference" to row(LEAF, SKIP, "the member is not written", Shape.MANAGED_REFERENCE),
        "${ANNOTATION}JsonClassDescription" to row(NEUTRAL, NEUTRAL, "a description"),
        "${ANNOTATION}JsonCreator" to row(NEUTRAL, NEUTRAL, "how the reader builds the class"),
        "${ANNOTATION}JsonDeserializeAs" to row(NEUTRAL, NEUTRAL, "the class the reader builds"),
        "${ANNOTATION}JsonEnumDefaultValue" to row(NEUTRAL, NEUTRAL, "an enumeration's default on the read"),
        "${ANNOTATION}JsonFilter" to row(LEAF, VALUE, "a filter of the written properties", Shape.FILTER),
        "${ANNOTATION}JsonFormat" to
            row(LEAF, VALUE, "a shape or a format of the value", Shape.SCALAR, Shape.ENUM, Shape.SHAPE_FORMAT),
        "${ANNOTATION}JsonGetter" to row(LEAF, SKIP, "a getter of a name the compiler does not read", Shape.RENAME),
        "${ANNOTATION}JsonIdentityInfo" to
            row(LEAF, VALUE, "a value written as its id after its first time", Shape.OBJECT_IDENTITY),
        "${ANNOTATION}JsonIdentityReference" to row(LEAF, VALUE, "a value written as its id", Shape.OBJECT_IDENTITY),
        "${ANNOTATION}JsonIgnore" to row(READ, READ, "the member is not written (#7704)", Shape.IGNORAL),
        "${ANNOTATION}JsonIgnoreProperties" to
            row(READ, VALUE, "the class's names not written; on a member, the value's", Shape.IGNORAL),
        "${ANNOTATION}JsonIgnoreType" to
            row(READ, NEUTRAL, "a member of the type is not written; a type's alone", Shape.IGNORAL),
        "${ANNOTATION}JsonInclude" to
            row(NEUTRAL, NEUTRAL, "whether a value is written, not under which name", Shape.INCLUSION),
        "${ANNOTATION}JsonIncludeProperties" to
            row(LEAF, VALUE, "the class's names written, which the compiler does not read", Shape.IGNORAL),
        "${ANNOTATION}JsonKey" to row(NEUTRAL, NEUTRAL, "the class as a map's key", Shape.CONTAINER),
        "${ANNOTATION}JsonManagedReference" to
            row(NEUTRAL, NEUTRAL, "written as any other member", Shape.MANAGED_REFERENCE),
        "${ANNOTATION}JsonMerge" to row(NEUTRAL, NEUTRAL, "how the reader updates a value"),
        "${ANNOTATION}JsonProperty" to row(
            NEUTRAL,
            READ,
            "the member's name, where the compiler reads it (else SKIP)",
            Shape.RENAME,
            Shape.ACCESS,
        ),
        "${ANNOTATION}JsonPropertyDescription" to row(NEUTRAL, NEUTRAL, "a description"),
        "${ANNOTATION}JsonPropertyOrder" to row(NEUTRAL, NEUTRAL, "the order of the written names"),
        "${ANNOTATION}JsonRawValue" to row(LEAF, VALUE, "the value written as raw JSON", Shape.VALUE),
        "${ANNOTATION}JsonRootName" to row(NEUTRAL, NEUTRAL, "a root wrapper Wow's JSON never writes"),
        "${ANNOTATION}JsonSerializeAs" to row(LEAF, VALUE, "the value written as another class", Shape.VALUE),
        "${ANNOTATION}JsonSetter" to row(
            NEUTRAL,
            NEUTRAL,
            "the reader's setter; with a name, a rename the compiler does not read (SKIP)",
            Shape.RENAME,
        ),
        "${ANNOTATION}JsonSubTypes" to
            row(READ, VALUE, "the alternatives a type lists (#7869); on a member, its value's", Shape.UNION),
        "${ANNOTATION}JsonTypeId" to row(LEAF, SKIP, "the member written as the type id", Shape.UNION),
        "${ANNOTATION}JsonTypeInfo" to row(
            READ,
            VALUE,
            "a type id beside the properties (a wrapper is a LEAF); on a member, its value's",
            Shape.UNION,
        ),
        "${ANNOTATION}JsonTypeName" to row(NEUTRAL, NEUTRAL, "the class's type id", Shape.UNION),
        "${ANNOTATION}JsonUnwrapped" to row(
            LEAF,
            SKIP,
            "the member's properties written in its owner's place, under names of their own",
            Shape.UNWRAPPED,
        ),
        "${ANNOTATION}JsonValue" to row(LEAF, LEAF, "the class written as one member's value", Shape.VALUE),
        "${ANNOTATION}JsonView" to row(NEUTRAL, NEUTRAL, "a view Wow's JSON never selects", Shape.VIEW),
        "${DATABIND}EnumNaming" to
            row(NEUTRAL, NEUTRAL, "an enumeration's names; an enumeration is a leaf", Shape.ENUM),
        "${DATABIND}JacksonStdImpl" to row(NEUTRAL, NEUTRAL, "marks Jackson's own serializers"),
        "${DATABIND}JsonAppend" to
            row(NEUTRAL, NEUTRAL, "names written beside the class's, with no constant", Shape.OPEN_OBJECT),
        "${DATABIND}JsonDeserialize" to row(NEUTRAL, NEUTRAL, "how the reader reads the value"),
        "${DATABIND}JsonNaming" to
            row(READ, NEUTRAL, "the class's naming strategy, which the compiler runs", Shape.RENAME),
        "${DATABIND}JsonPOJOBuilder" to row(NEUTRAL, NEUTRAL, "the reader's builder"),
        "${DATABIND}JsonSerialize" to row(LEAF, VALUE, "a serializer or a converter of the value", Shape.VALUE),
        "${DATABIND}JsonTypeIdResolver" to row(LEAF, VALUE, "a resolver of the type id", Shape.UNION),
        "${DATABIND}JsonTypeResolver" to
            row(LEAF, VALUE, "a resolver of the type id and where it is written", Shape.UNION),
        "${DATABIND}JsonValueInstantiator" to row(NEUTRAL, NEUTRAL, "how the reader builds the class"),
        // Not Jackson's: what databind's JavaBeans helper reads.
        "java.beans.ConstructorProperties" to
            row(NEUTRAL, NEUTRAL, "the reader's names of a constructor's parameters; the written ones stay"),
        "java.beans.Transient" to
            row(NEUTRAL, SKIP, "an accessor Jackson ignores, as `@JsonIgnore` (not `false`)", Shape.IGNORAL),
        // Not Jackson's: what the Kotlin module reads.
        "kotlin.Metadata" to row(NEUTRAL, NEUTRAL, "a Kotlin class, whose properties the compiler reads as declared"),
        "kotlin.jvm.JvmInline" to
            row(LEAF, NEUTRAL, "a value class, which the Kotlin module writes as its value", Shape.VALUE),
        // Not Jackson's: what changes the JVM members Jackson collects.
        "kotlin.jvm.JvmField" to row(NEUTRAL, NEUTRAL, "a public field in the getter's place, of the property's name"),
        // A getter Kotlin names apart is a bean name the compiler does not read (#7852).
        "kotlin.jvm.JvmName" to row(NEUTRAL, SKIP, "a JVM name, which is the getter's bean name", Shape.RENAME),
        "kotlin.jvm.JvmSynthetic" to
            row(NEUTRAL, SKIP, "a synthetic accessor, which Jackson does not collect", Shape.IGNORAL),
        // Java's `transient`, a modifier, is read as this.
        "kotlin.jvm.Transient" to row(
            NEUTRAL,
            SKIP,
            "a transient field, which the state's schema leaves out with its getter, though Jackson writes the getter",
            Shape.IGNORAL,
        ),
    )

    /**
     * The row of the annotation class [qualifiedName]: its own; a Jackson annotation without one is a leaf of an
     * [Shape.UNKNOWN] shape, as one a later Jackson adds is until it has a row; null for an annotation Jackson does
     * not read.
     */
    fun annotation(qualifiedName: String): AnnotationRow? = ANNOTATIONS[qualifiedName]
        ?: AnnotationRow(setOf(Shape.UNKNOWN), LEAF, LEAF, "a Jackson annotation the table does not hold").takeIf {
            JACKSON_PACKAGES.any { qualifiedName.startsWith("$it.") }
        }

    /**
     * The supertypes, by qualified name, one of which makes a class no bean, with the shape Jackson writes it in: what
     * Jackson writes before it looks for a bean (a container, a map and its entry, a reference, text, a number, a date,
     * a time zone, a stream, a path, an address, a byte buffer, a charset, a class loader), a throwable, and Jackson's
     * own: a tree and a class that serializes itself, Jackson 3's and Jackson 2's (which Jackson 3 writes as a bean of
     * its getters, and the Manifest's generator refuses).
     */
    val LEAF_SUPERTYPES: Map<String, Shape> = mapOf(
        "kotlin.collections.Collection" to Shape.CONTAINER,
        "java.util.Collection" to Shape.CONTAINER,
        "kotlin.collections.Map" to Shape.CONTAINER,
        "java.util.Map" to Shape.CONTAINER,
        "kotlin.collections.Map.Entry" to Shape.CONTAINER,
        "java.util.Map.Entry" to Shape.CONTAINER,
        "kotlin.CharSequence" to Shape.SCALAR,
        "java.lang.CharSequence" to Shape.SCALAR,
        "kotlin.Number" to Shape.SCALAR,
        "java.lang.Number" to Shape.SCALAR,
        "kotlin.Throwable" to Shape.UNKNOWN,
        "java.lang.Throwable" to Shape.UNKNOWN,
        "java.util.Date" to Shape.SCALAR,
        "java.util.Calendar" to Shape.SCALAR,
        "java.util.TimeZone" to Shape.SCALAR,
        "java.util.stream.BaseStream" to Shape.CONTAINER,
        "java.nio.ByteBuffer" to Shape.SCALAR,
        "java.nio.file.Path" to Shape.SCALAR,
        "java.nio.charset.Charset" to Shape.SCALAR,
        "java.net.InetAddress" to Shape.SCALAR,
        "java.net.InetSocketAddress" to Shape.SCALAR,
        "java.lang.ClassLoader" to Shape.UNKNOWN,
        "java.util.Optional" to Shape.REFERENCE,
        "java.util.concurrent.atomic.AtomicReference" to Shape.REFERENCE,
        "tools.jackson.databind.JsonNode" to Shape.TREE,
        "tools.jackson.core.TreeNode" to Shape.TREE,
        "tools.jackson.databind.JacksonSerializable" to Shape.VALUE,
        JACKSON_2_TREE to Shape.UNKNOWN,
        "com.fasterxml.jackson.core.TreeNode" to Shape.UNKNOWN,
        "com.fasterxml.jackson.databind.JsonSerializable" to Shape.UNKNOWN,
    )

    /** The base class of Jackson 2's trees, which Wow's JSON, Jackson 3's, writes as a bean, not as the JSON it holds. */
    const val JACKSON_2_TREE: String = "com.fasterxml.jackson.databind.JsonNode"

    /** Wow's own classes its JSON writes by a serializer of its own (a mix-in's or a module's), not as beans. */
    val WOW_WRITTEN: Map<String, Shape> = listOf(
        "me.ahoo.wow.api.aggregate.AggregateRef",
        "me.ahoo.wow.spi.log.Transport",
        "me.ahoo.wow.spi.state.PublishedState",
        "me.ahoo.wow.spi.state.StateEventPayload",
    ).associateWith { Shape.VALUE }

    /** The platform's packages, whose classes are no application's: Kotlin's and the JDK's. */
    val PLATFORM_PACKAGES: List<String> = listOf("java.", "javax.", "kotlin.")

    /** The packages a walk of what a mapper writes or reads does not enter: the platform's and Jackson 3's own. */
    val UNWALKED_PACKAGES: List<String> = PLATFORM_PACKAGES + "tools.jackson."

    private const val SER = "tools.jackson.databind.ser."
    private const val TYPE_SER = "tools.jackson.databind.jsontype.impl."
    private const val JAVA_TIME = "tools.jackson.databind.ext.javatime.ser."
    private const val KOTLIN = "tools.jackson.module.kotlin."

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
        // A converter's: a value class, the Kotlin module's (kotlin.time.Duration's too, which Wow describes as a scalar).
        "${SER}std.StdConvertingSerializer" to Shape.VALUE,
        "${SER}jackson.JacksonSerializableSerializer" to Shape.TREE,
        "${SER}impl.UnknownSerializer" to Shape.UNKNOWN,
        // Containers and references.
        "${SER}jdk.CollectionSerializer" to Shape.CONTAINER,
        "${SER}jdk.StringCollectionSerializer" to Shape.CONTAINER,
        "${SER}jdk.IndexedStringListSerializer" to Shape.CONTAINER,
        "${SER}jdk.ObjectArraySerializer" to Shape.CONTAINER,
        "${SER}jdk.JDKArraySerializers\$IntArraySerializer" to Shape.CONTAINER,
        "${SER}jdk.MapSerializer" to Shape.CONTAINER,
        "${SER}jdk.AtomicReferenceSerializer" to Shape.REFERENCE,
        "tools.jackson.databind.ext.jdk8.Jdk8OptionalSerializer" to Shape.REFERENCE,
        // Scalars.
        "${SER}jdk.StringSerializer" to Shape.SCALAR,
        // Text by toString: a character, a period, a zone offset.
        "${SER}std.ToStringSerializer" to Shape.SCALAR,
        "${SER}jdk.BooleanSerializer" to Shape.SCALAR,
        "${SER}jdk.ByteArraySerializer" to Shape.SCALAR,
        "${SER}jdk.JDKStringLikeSerializer" to Shape.SCALAR,
        "${SER}jdk.UUIDSerializer" to Shape.SCALAR,
        "${SER}jdk.NumberSerializer" to Shape.SCALAR,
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
