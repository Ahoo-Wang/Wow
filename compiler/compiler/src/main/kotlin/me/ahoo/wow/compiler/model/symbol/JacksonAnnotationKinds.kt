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

package me.ahoo.wow.compiler.model.symbol

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.manifest.ContractShapes.Shape

/**
 * What an annotation does to the query paths the compiler names below a class, as the compiler reads it: the one
 * table of every annotation Wow's JSON mappers honour, by where it stands, each row with the shapes
 * ([ContractShapes.Shape]) it produces. `ContractShapesTableTest` (in `manifest-tools`) holds that it has a row for
 *
 * - every annotation class of Jackson's packages (`com.fasterxml.jackson.annotation`,
 *   `tools.jackson.databind.annotation`);
 * - every other annotation class the code of `jackson-databind` and `jackson-module-kotlin` names, which their
 *   introspectors read: `java.beans.Transient` and `java.beans.ConstructorProperties` (databind's JavaBeans helper),
 *   `kotlin.Metadata` and `kotlin.jvm.JvmInline` (the Kotlin module);
 * - the Kotlin annotations that change the JVM members Jackson collects, which no mapper reads as annotations:
 *   `kotlin.jvm.JvmField`, `kotlin.jvm.Transient` (Java's `transient` too, which the compiler reads as a modifier),
 *   `kotlin.jvm.JvmName` and `kotlin.jvm.JvmSynthetic` on an accessor.
 *
 * The compiler cannot ask Jackson: it reads symbols before the classes exist. So a path continues into a class only
 * when the compiler can tell it is a plain bean whose written names it knows, and an annotation it does not read, on
 * the class, a supertype or a member, ends the path, as [AnnotationKind] says. Fewer constants is a loss a query makes
 * up with the path's text; a constant Jackson writes no path for stops the build.
 *
 * What no annotation of the class shows is not the compiler's to know: a mix-in a mapper registers for the class, or a
 * serializer a module registers for its type. A constant below such a class names a path Jackson does not write, and
 * the Manifest's generation stops on it (`StateQueryFields`), naming the class and the remedy that changes nothing
 * Jackson writes or reads: `wow { queryLeaves.add("<the class>") }`.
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

/** The [AnnotationKind] of each annotation, on a class (or a supertype) and on a member, with why. */
@InternalWowApi
object JacksonAnnotationKinds {
    /**
     * An annotation's kind [onClass], where the class or one of its supertypes carries it, and [onMember], where a
     * property, its field, getter, setter or constructor parameter, or a function carries it; [why] says what Jackson
     * does with it. On a class anything but [AnnotationKind.READ] and [AnnotationKind.NEUTRAL] is a leaf. [shapes] are
     * the shapes it produces: none for one that changes neither a name nor the shape (a description, an order, a
     * reader's setting).
     */
    @InternalWowApi
    data class Kinds(val onClass: AnnotationKind, val onMember: AnnotationKind, val why: String, val shapes: Set<Shape>)

    /** The packages whose annotations Jackson 3 reads: one of theirs without a row is a leaf ([kindsOf]). */
    val JACKSON_PACKAGES = listOf("com.fasterxml.jackson.annotation", "tools.jackson.databind.annotation")

    private val READ = AnnotationKind.READ
    private val NEUTRAL = AnnotationKind.NEUTRAL
    private val VALUE = AnnotationKind.VALUE
    private val SKIP = AnnotationKind.SKIP
    private val LEAF = AnnotationKind.LEAF

    private const val ANNOTATION = "com.fasterxml.jackson.annotation."
    private const val DATABIND = "tools.jackson.databind.annotation."

    private fun row(onClass: AnnotationKind, onMember: AnnotationKind, why: String, vararg shapes: Shape) =
        Kinds(onClass, onMember, why, shapes.toSet())

    /** Every row, by the annotation class's qualified name. */
    val TABLE: Map<String, Kinds> = mapOf(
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
     * The kinds of the annotation class [qualifiedName]: its row; a Jackson annotation without one is a leaf of an
     * [Shape.UNKNOWN] shape, as one a later Jackson adds is until it has a row; null for an annotation Jackson does not
     * read.
     */
    fun kindsOf(qualifiedName: String): Kinds? = TABLE[qualifiedName]
        ?: Kinds(LEAF, LEAF, "a Jackson annotation the table does not hold", setOf(Shape.UNKNOWN)).takeIf {
            JACKSON_PACKAGES.any { qualifiedName.startsWith("$it.") }
        }
}
