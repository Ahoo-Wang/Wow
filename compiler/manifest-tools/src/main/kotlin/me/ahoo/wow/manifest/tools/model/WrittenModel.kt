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

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonInclude
import me.ahoo.wow.manifest.ContractShapes.Shape
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedParameter
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KParameter
import kotlin.reflect.KType

/**
 * What Wow's JSON writes and reads of a root class, as one closed model: the serializers a mapper builds for it and
 * the deserializers it builds to read it, walked once ([WrittenModelWalk]), never through the format visitor, which is
 * silent or wrong for type ids, identities, views, value classes and the rest the H7 probe found (#7812).
 *
 * A bean is one [WrittenNode.Object] in [objects] for each serializer the writer builds of it: the same class is
 * written otherwise where a property's `@JsonIgnoreProperties`, `@JsonIncludeProperties` or `@JsonFormat` gives it
 * a serializer of its own, so a position holds a [WrittenNode.Bean] of the object met there, and a recursive type ends
 * on the object it is already in. A generic class is an object for each way its Kotlin type arguments take null
 * (`Box<Home>`, `Box<Home?>`), which its [JavaType] does not tell ([KotlinArguments]). The model decides nothing: a
 * shape whose verdict is refused, or a serializer no row classes, is reported where it stands
 * ([WrittenNode.Object.shapes], [WrittenNode.Property.shapes], [WrittenNode.Unknown]), and each user decides what to do
 * with it. A user reads what an object writes in its own place through [writtenOf], never by unwrapping a property
 * itself.
 *
 * What a node refers to by an index, the walk that made the model has, which goes on for a value that is no place of
 * the model's own ([WrittenNode.Later]) when that is first asked for ([laterAt]).
 */
internal class WrittenModel(val root: WrittenNode, private val walked: WalkedNodes, reached: Int) {
    /** Objects reached directly in the primary walk (excluding phase-two held value-class interiors). */
    val objects: List<WrittenNode.Object> by lazy { List(reached, walked::objectAt) }

    /** The object [bean] stands for (from either the primary walk or a phase-two held value-class walk). */
    fun objectOf(bean: WrittenNode.Bean): WrittenNode.Object = walked.objectAt(bean.ref)

    /** The object [node] is, through a [WrittenNode.Bean]; null for a node of another kind. */
    fun objectOf(node: WrittenNode): WrittenNode.Object? = when (node) {
        is WrittenNode.Bean -> objectOf(node)
        is WrittenNode.Object -> node
        else -> null
    }

    /** The held node at [node]'s place when [node] is a [WrittenNode.Declared] with a phase-two [WrittenNode.Declared.ref]. */
    fun heldAt(node: WrittenNode): WrittenNode =
        (node as? WrittenNode.Declared)?.ref?.let(walked::heldAt) ?: node

    /**
     * The node of [value], walked now if nothing asked for it before: what a [WrittenNode.Declared] is written as
     * ([WrittenNode.Declared.written]), or a value of an object's any-getter or any-setter. No object met in it joins
     * [objects].
     */
    fun laterAt(value: WrittenNode.Later): WrittenNode = walked.laterAt(value.ref)

    /** Whether [node] (or its phase-two held node) is skipped by [declared] class overrides. */
    fun isDeclared(node: WrittenNode, declared: Set<String>): Boolean {
        if (node !is WrittenNode.Declared || node.ref == null || node.honorsOwnOverride) {
            if (node.type.rawClass.name in declared) return true
        }
        return heldAt(node).type.rawClass.name in declared
    }

    /**
     * The names [owner] writes in its own place, in its writer's order: each property's, an unwrapped one's value's
     * in its stead (at any depth), an external type id beside its value, an any-getter's place and the appended
     * attributes; each pointing at the property and the object it comes from. An unwrapped value's object is the one
     * the writer writes in its owner's place, its properties under the names written there.
     */
    fun writtenOf(owner: WrittenNode.Object): List<WrittenNode.Placed> = placed(owner, emptyList())

    private fun placed(owner: WrittenNode.Object, through: List<WrittenNode.Property>): List<WrittenNode.Placed> =
        buildList {
            fun place(name: String, kind: WrittenNode.Placed.Kind, property: WrittenNode.Property?) =
                add(WrittenNode.Placed(name, kind, property, owner, through))
            for (property in owner.properties.filter { it.written }) {
                val inner = property.unwrapped?.let { objectOf(property.node) }
                if (inner != null) {
                    addAll(placed(inner, through + property))
                    continue
                }
                place(property.name, WrittenNode.Placed.Kind.PROPERTY, property)
                val typeId = (property.node as? WrittenNode.Union)?.typeId
                if (typeId?.inclusion == WrittenNode.TypeIdInclusion.EXTERNAL_PROPERTY && typeId.property != null) {
                    place(typeId.property, WrittenNode.Placed.Kind.TYPE_ID, property)
                }
            }
            owner.open?.anyGetter?.let { place(it, WrittenNode.Placed.Kind.ANY_GETTER, null) }
            owner.open?.appended.orEmpty().forEach { place(it, WrittenNode.Placed.Kind.APPENDED, null) }
        }

    companion object {
        /**
         * The model of [root] as [writer] writes it and [reader] reads it, walked anew: Wow's state mapper both ways
         * by default, which writes a state, an event and what they hold, and reads a snapshot back. A build's users
         * share one walk of each through [WrittenModels].
         */
        fun of(root: Class<*>, writer: JsonMapper = StateJson.mapper, reader: JsonMapper = writer): WrittenModel =
            of(writer.constructType(root), writer, reader)

        /** The model of [root], a type with its arguments bound (`Box<Knock>`), as [of] walks a class. */
        fun of(root: JavaType, writer: JsonMapper, reader: JsonMapper): WrittenModel =
            WrittenModelWalk(writer, reader).model(root)
    }
}

/**
 * The models one run of the Manifest tools walks, one for each root and pair of mappers, which every user of the run
 * shares. The run holds it and drops it at its end: nothing static holds a root's class, its class loader or a mapper
 * past the run (a Gradle daemon keeps the plugin's classes between builds). Mappers are the same only as the same
 * instances, so two mappers configured otherwise never share a model.
 */
internal class WrittenModels {
    private val models = ConcurrentHashMap<Walked, WrittenModel>()

    /** The one walk of the types asked as declared ([asDeclared]), which walks what they share once. */
    private val declaredWalk by lazy { WrittenModelWalk(StateJson.mapper, StateJson.mapper) }
    private val declared = HashMap<JavaType, WrittenModel>()

    /** [root]'s model as [writer] writes it and [reader] reads it, walked once in this run. */
    fun of(root: Class<*>, writer: JsonMapper = StateJson.mapper, reader: JsonMapper = writer): WrittenModel =
        of(writer.constructType(root), writer, reader)

    /** [root]'s model, a type with its arguments bound, walked once in this run. */
    fun of(root: JavaType, writer: JsonMapper, reader: JsonMapper): WrittenModel =
        models.computeIfAbsent(Walked(root, writer, reader)) { WrittenModel.of(root, writer, reader) }

    /**
     * [type] by the serializer Wow's state mapper has of the type itself, where no property that holds it says
     * otherwise and no value's class is asked: an abstract type is the object of its own accessors, a polymorphic one
     * without its type id. A rule that goes from type to type by the paths they stand at reads each so
     * ([WrittenPlaces]).
     */
    fun asDeclared(type: JavaType): WrittenModel =
        synchronized(declaredWalk) { declared.getOrPut(type) { declaredWalk.declared(type) } }

    /** A root and its mappers; `JsonMapper` keeps `Object`'s equality, so its mappers are equal as the same instances. */
    private data class Walked(val root: JavaType, val writer: JsonMapper, val reader: JsonMapper)
}

/** What the nodes of a model refer to by an index, as the walk that made them has it. */
internal interface WalkedNodes {
    /** The object of the index [ref] ([WrittenNode.Bean.ref]). */
    fun objectAt(ref: Int): WrittenNode.Object

    /** The held node of the index [ref] ([WrittenNode.Declared.ref]). */
    fun heldAt(ref: Int): WrittenNode

    /** The node of the index [ref] that is walked when it is first asked for ([WrittenNode.Later.ref]). */
    fun laterAt(ref: Int): WrittenNode
}

/** A node of what Wow's JSON writes, of its [type]. */
internal sealed interface WrittenNode {
    val type: JavaType

    /**
     * A bean written as an object of its [properties], those written and those only read, in the order the writer
     * writes them, the read ones last. [open] says what it writes beside its properties; [anySetter] the class whose
     * `@JsonAnySetter` reads the names it has no property of (the class its reader reads, or that class's builder; null
     * for none); [readsProperties] whether its reader reads it property by property (false for a
     * deserializer, a converter or a delegating creator of its own, which reads it whole); [shapes] the shapes its
     * writer's or reader's state shows that no node kind tells: an object identity, a filter, an array shape, a
     * managed reference's back side. [convertedFrom] is the class a converter of its class's own reads it from, by the
     * properties of that one, before the converter runs; null for any other reader. [anyGetterValue] is a value of its
     * any-getter's map, as the writer writes it, and [anySetterValue] one its any-setter takes, as the writer writes one
     * of that type, each null for none; [appendedTypes] the declared type of each name [open] appends; [kotlinType] the
     * Kotlin type this object was walked as, carrying type-argument nullability when known (null otherwise, #10549).
     */
    data class Object(
        override val type: JavaType,
        val properties: List<Property>,
        val open: Open?,
        val anySetter: Class<*>?,
        val readerKind: ReaderKind,
        val shapes: Set<Shape>,
        val holderReadIgnored: Set<String> = emptySet(),
        val holderWriteIgnored: Set<String> = emptySet(),
        val holderIncluded: Set<String>? = null,
        val convertedFrom: JavaType? = null,
        val anyGetterValue: Later? = null,
        val anySetterValue: Later? = null,
        val anySetterReadWhole: Boolean = false,
        val appendedTypes: kotlin.collections.Map<String, JavaType> = emptyMap(),
        val kotlinType: KType? = null,
    ) : WrittenNode {
        /** Whether its reader reads it property by property (false for delegating/scalar/custom/unreadable). */
        val readsProperties: Boolean get() = readerKind == ReaderKind.PROPERTIES

        /** The property written or read under [name]; null for none. */
        fun property(name: String): Property? = properties.firstOrNull { it.name == name }
    }

    /**
     * How the reader reads a bean written as an [Object]: property by property ([PROPERTIES]), via a delegating or
     * scalar-only creator ([DELEGATING]), via a custom deserializer or converter ([CUSTOM]), or not at all because
     * Jackson refuses to build a deserializer for it or returns its placeholder `AbstractDeserializer` ([UNREADABLE]).
     */
    enum class ReaderKind { PROPERTIES, DELEGATING, CUSTOM, UNREADABLE }

    /**
     * A property of an [Object]: the [name] it is written under (read under, when it is not written), Jackson's
     * [internalName] of it, the class [declaring] the member that writes it (when none writes it, the field that holds
     * it or its setter, else the member that reads it), by which and its internal name a schema of it is declared, the
     * class [reading] the reader's member that reads it (an unwrapped constructor parameter's constructor; null for
     * none: not read, read as an unwrapped value no member of the reader reads, or a custom `ValueInstantiator` creator
     * property with no backing member), and the [node] of its value.
     * [written] whether the writer writes it, [read] how the reader reads it (null for not at all) and [required]
     * whether the reader requires it; [suppressed] the values it is not written for, by its own `@JsonInclude` or its
     * class's: as the writer has it, or, where the writer never writes it ([writeOnly]), as the mapper that sends a
     * command has it ([CommandBodyJson][me.ahoo.wow.spi.json.CommandBodyJson]), the only one that writes it;
     * [contentSuppressed] the container or reference content values it is not written for
     * (`@JsonInclude(content = ...)`); [unwrapped] the prefix and suffix its `@JsonUnwrapped` gives, when it is
     * unwrapped, its [node] then the object written in its owner's place under the names written there
     * ([WrittenModel.writtenOf] places them), or, for a value only read, read there (a write-only one, which nothing
     * places); [ownSerializer] the class of the serializer it is written by when that is not the one its value's type
     * has (a property's `@JsonSerialize` or `@JsonFormat`, a module's choice); [sensitive] whether it carries
     * `@Sensitive`, itself, through an annotation class or on its value's class; [writeOnlyMark] whether a member
     * Jackson holds for it says `WRITE_ONLY`; [setAgain] whether a creator reads it as a Kotlin `var`
     * whose setter Jackson reads, and Wow's JSON writes, under another name, which sets the value again once the
     * constructor has run (#9143); [nullHandling] how the reader handles a JSON `null` for the property;
     * [contentNullHandling] how the reader handles a JSON `null` element or map value (`@JsonSetter(contentNulls = ...)`);
     * [readWhole] whether the property names a deserializer or a converter of its own, for its value or its elements,
     * and [convertedFrom] the type the converter reads first;
     * [shapes] the shapes its writer's or reader's state shows: a rename, an inclusion, an access, a view, a managed
     * reference. [owner] is the class whose object it is of; [accessor] the member the writer reads its value from,
     * with the annotations Jackson merges on it (null for one not written); [members] every member Jackson holds for
     * it, to write it or to read it; [aliases] the other names it is read under (`@JsonAlias`); [format] the format its
     * `@JsonFormat`, or the writer's own for its value's class, gives it when that sets a shape or a pattern (null
     * otherwise); [parameter] the creator's parameter it is read by, null for none; [customFilters] the filters that
     * decide which values it, or an entry of it, is not written for ([Suppressed.CUSTOM]).
     */
    data class Property(
        val name: String,
        val internalName: String,
        val declaring: Class<*>?,
        val reading: Class<*>?,
        val node: WrittenNode,
        val written: Boolean,
        val read: Read?,
        val required: Boolean,
        val suppressed: Suppressed,
        val unwrapped: Unwrapping?,
        val ownSerializer: String?,
        val sensitive: Boolean,
        val writeOnlyMark: Boolean,
        val shapes: Set<Shape>,
        val setAgain: Boolean = false,
        val unreadableValue: Boolean = false,
        val nullHandling: NullHandling = NullHandling.SET,
        val contentSuppressed: Suppressed = Suppressed.NEVER,
        val contentNullHandling: NullHandling = NullHandling.SET,
        val backReference: Boolean = false,
        val readWhole: Boolean = false,
        val readByTypeId: Boolean = false,
        val convertedFrom: JavaType? = null,
        val owner: Class<*>? = null,
        val accessor: AnnotatedMember? = null,
        val members: List<AnnotatedMember> = emptyList(),
        val aliases: Set<String> = emptySet(),
        val format: JsonFormat.Value? = null,
        val parameter: CreatorParameter? = null,
        val customFilters: CustomFilters = CustomFilters.NONE,
    ) {
        /** Whether the reader reads it and the writer writes none of it. */
        val writeOnly: Boolean get() = read != null && !written

        /**
         * Its Kotlin type as [owner] holds it, which says of the value and of each type argument whether it takes null:
         * what [owner] binds a supertype's type parameter to stands in that one's place (`String?` for the `value` of a
         * `Box<String?>`), and a type parameter of [owner] itself stays one. Its creator's parameter's where no property
         * of a Kotlin class is behind it; null for a Java class's.
         */
        val kotlinType: KType? by lazy {
            owner?.let { holder ->
                members.firstNotNullOfOrNull { held -> KotlinMembers.boundTypeOf(holder, held.member) }
            } ?: parameter?.kotlin?.type
        }
    }

    /** The [parameter] of a creator that the reader reads a property by, [required] as Jackson marks it. */
    data class CreatorParameter(val parameter: AnnotatedParameter, val required: Boolean) {
        /**
         * The parameter of the Kotlin function it is one of ([KotlinCreators.parameterOf]); null for a Java class's,
         * whose creators the Kotlin module does not read.
         */
        val kotlin: KParameter? by lazy {
            parameter.takeIf { it.declaringClass.isAnnotationPresent(Metadata::class.java) }
                ?.let { attempt { KotlinCreators.parameterOf(it) } }
        }

        /** Whether it has a default, which the Kotlin module gives it when a body leaves the property out. */
        val hasDefault: Boolean get() = kotlin?.isOptional == true

        /** Whether it takes null: a Kotlin one as its type says, a Java one unless it is a primitive. */
        val takesNull: Boolean
            get() = kotlin?.let { KotlinMembers.takesNull(it.type) } ?: !parameter.rawType.isPrimitive
    }

    /**
     * A value of [type] that is no place of the model's own, its node walked when it is first asked for by its [ref]
     * ([WrittenModel.laterAt]): walking a model neither pays for it nor fails on it.
     */
    data class Later(val type: JavaType, val ref: Int)

    /** How the reader treats a JSON `null` for a property: sets it ([SET]), skips it ([SKIP]), or coerces to empty ([AS_EMPTY]). */
    enum class NullHandling { SET, SKIP, AS_EMPTY }

    /** How a reader reads a property: by a creator's parameter, a setter, a field, a builder, or a getter's value. */
    enum class Read { CREATOR, SETTER, FIELD, BUILDER, SETTERLESS, OTHER }

    /**
     * The values a property is not written for: none, null, null or an absent reference, an empty value, its default,
     * or those a filter of its own (`JsonInclude.Include.CUSTOM`) decides.
     */
    enum class Suppressed { NEVER, NULL, ABSENT, EMPTY, DEFAULT, CUSTOM }

    /**
     * The filters of a property's `@JsonInclude(CUSTOM)`: [value] of its value, [content] of what its value contains;
     * each null where that inclusion is another.
     */
    data class CustomFilters(val value: CustomFilter?, val content: CustomFilter?) {
        companion object {
            val NONE = CustomFilters(null, null)

            /** The filters [inclusion], a property's merged one, leaves values out by; none where it names no such one. */
            fun of(inclusion: JsonInclude.Value?): CustomFilters {
                if (inclusion == null) return NONE
                fun filter(include: JsonInclude.Include?, type: Class<*>?): CustomFilter? =
                    if (include == JsonInclude.Include.CUSTOM) CustomFilter(type) else null
                return CustomFilters(
                    filter(inclusion.valueInclusion, inclusion.valueFilter),
                    filter(inclusion.contentInclusion, inclusion.contentFilter),
                )
            }
        }
    }

    /** One filter, by its class; [type] is null where the mark names none, which leaves out a `null` alone. */
    data class CustomFilter(val type: Class<*>?)

    /**
     * An unwrapped property's [prefix] and [suffix], as `@JsonUnwrapped` gives them, and whether its value may be null,
     * of which Jackson writes no name: as the class that declares it says ([takesNull], a type parameter's taken as
     * never null), and as the object it is of holds it ([mayHoldNull]), with what a subclass or a holder gives that type
     * parameter (`Base<Home?>`, #10549).
     */
    data class Unwrapping(
        val prefix: String,
        val suffix: String,
        val takesNull: Boolean,
        val mayHoldNull: Boolean = takesNull,
    )

    /**
     * What an object writes beside its properties: its any-getter's entries, which take the place of the property
     * [anyGetter] names (the writer's name of it), and the names of its [appended] virtual properties (`@JsonAppend`).
     */
    data class Open(val anyGetter: String?, val appended: List<String>)

    /**
     * A name an object writes in its own place ([WrittenModel.writtenOf]), of a [kind]: the [property] of [owner] it
     * comes from (none for an any-getter's place and an appended attribute), reached [through] the unwrapped
     * properties that hold [owner]'s value, outermost first.
     */
    data class Placed(
        val name: String,
        val kind: Kind,
        val property: Property?,
        val owner: Object,
        val through: List<Property>,
    ) {
        /** A property's value, an external type id beside it, an any-getter's entries, an appended attribute. */
        enum class Kind { PROPERTY, TYPE_ID, ANY_GETTER, APPENDED }
    }

    /** A bean at a position: the [Object] the writer writes there, [ref] resolved via [WrittenModel.objectOf]. */
    data class Bean(override val type: JavaType, val ref: Int) : WrittenNode

    /** A scalar Wow's JSON writes by the [serializer] of that class. */
    data class Scalar(
        override val type: JavaType,
        val serializer: String,
        val unreadable: Boolean = false,
    ) : WrittenNode

    /** An enumeration, written as its [values], in declaration order. */
    data class Enum(override val type: JavaType, val values: List<EnumValue>) : WrittenNode

    /** What is written of the enumeration's [constant]: the JSON [value] of a [kind] (its text for a string). */
    data class EnumValue(val constant: String, val value: String?, val kind: JsonKind)

    /** The kind of a JSON scalar. */
    enum class JsonKind { STRING, INTEGER, NUMBER, BOOLEAN, NULL }

    /** An array or a collection of [element]s. */
    data class Array(
        override val type: JavaType,
        val element: WrittenNode,
        val unreadable: Boolean = false,
    ) : WrittenNode

    /** A map of [key]s, written as names, to [value]s; [readableKey] is false when the reader has no key deserializer. */
    data class Map(
        override val type: JavaType,
        val key: WrittenNode,
        val value: WrittenNode,
        val readableKey: Boolean,
        val unreadable: Boolean,
    ) : WrittenNode

    /** A reference (`Optional`, `AtomicReference`), written as its [content] or as null. */
    data class Reference(
        override val type: JavaType,
        val content: WrittenNode,
        val unreadable: Boolean,
    ) : WrittenNode

    /**
     * A polymorphic value: its [typeId] (null for a sealed type with none, written as its subclass without an id) and
     * the [branches] a value is written as; [listed] the subtypes the property holding it lists itself (`@JsonSubTypes`
     * on the property, of its value or of its container's elements or values), whose leaves are among the branches
     * beside its type's own; [readAs] where its one branch is the class the reader reads an abstract type as
     * (`@JsonDeserialize(as = …)`), which no type id names: the writer writes each value as its own class, which may
     * be another, so the branch says what the reader reads and needs, not what every value writes; [readType] the
     * concrete class the reader reads values of this union as (when `@JsonDeserialize(as = …)` applies, beside named
     * subtypes or alone, #8096 item 2); [customReader] whether a custom deserializer overrides `deserializeWithType`
     * for this union so Jackson's own type-id resolver does not dispatch it; [unreadable] is true when [typeId] is null
     * and the reader has no deserializer for [type] itself.
     */
    data class Union(
        override val type: JavaType,
        val typeId: TypeId?,
        val branches: List<Branch>,
        val listed: List<Class<*>> = emptyList(),
        val readAs: Boolean = false,
        val readType: Class<*>? = null,
        val customReader: Boolean = false,
        val unreadable: Boolean = false,
    ) : WrittenNode

    /**
     * How a union writes its type id: where ([inclusion]), under which [property], of which kind ([id]), and whether
     * Jackson's type deserializer leaves the id property visible to the branch's reader ([visible]).
     */
    data class TypeId(
        val inclusion: TypeIdInclusion,
        val property: String?,
        val id: TypeIdKind,
        val visible: Boolean = false,
    )

    /** Where a type id is written, as `@JsonTypeInfo`'s `include` names the places. */
    enum class TypeIdInclusion { PROPERTY, WRAPPER_OBJECT, WRAPPER_ARRAY, EXTERNAL_PROPERTY, EXISTING_PROPERTY }

    /** What a type id is, as `@JsonTypeInfo`'s `use` names the kinds; a deduced one is none written. */
    enum class TypeIdKind { NONE, CLASS, MINIMAL_CLASS, NAME, SIMPLE_NAME, DEDUCTION, CUSTOM }

    /**
     * A branch of a union: the type id it is written with ([name], null for none), its [node], the class the reader's
     * type-id resolver maps [name] back to ([readAs]), and whether the branch and its [readAs] target are both read by
     * custom deserializers ([ownReader]).
     */
    data class Branch(
        val name: String?,
        val node: WrittenNode,
        val readAs: Class<*>? = null,
        val ownReader: Boolean = false,
    )

    /** Jackson 3's tree (`JsonNode`), any JSON value. */
    data class Tree(override val type: JavaType) : WrittenNode

    /**
     * A value written by a member or a serializer of its own ([Shape.VALUE]): `@JsonValue`, a value class, a converter
     * or a serializer an application or a module gives, [why] naming which. [held] is the type of what a value class
     * holds, which Wow's JSON writes in its place; null for any other value. [ref] indexes [WrittenModel]'s phase-two
     * held nodes when Wow's JSON writes the value class as what it holds at this place (#11248); [honorsOwnOverride]
     * is true when a class-level `schemaOverrides` entry for [type] applies at this place (boxed container value
     * classes, unlike unboxed properties whose schema generator sees the held type). [written] is the value written in
     * its place: what the `@JsonValue` member gives, what a value class holds, or what the converter gives; null for a
     * serializer or a deserializer of its own, which tells of none. [by] says who writes it. [canReadObject] is false
     * when Jackson's deserializer for [type] is a bean deserializer whose `ValueInstantiator` has none of a delegate,
     * properties, or default creator and therefore cannot read a JSON object back. [unreadable] is true when the
     * reader has no deserializer for [type] or only its placeholder `AbstractDeserializer`. [writtenMayBeNull] is true
     * when a `@JsonValue` member is declared nullable (`isMarkedNullable` in Kotlin, excluding inferred platform types
     * to match `ValueClassTypes.isNullable`), bound to a nullable Kotlin type argument at the use site (including Java
     * generic `@JsonValue` members), or annotated `@Nullable` in Java.
     */
    data class Declared(
        override val type: JavaType,
        val why: String,
        val held: JavaType? = null,
        val ref: Int? = null,
        val honorsOwnOverride: Boolean = false,
        val written: Later? = null,
        val by: DeclaredBy = DeclaredBy.OWN,
        val canReadObject: Boolean = true,
        val unreadable: Boolean = false,
        val writtenMayBeNull: Boolean = false,
    ) : WrittenNode

    /**
     * Who writes a [Declared] value: Jackson, by its class's `@JsonValue` member ([JSON_VALUE]); Wow's JSON, a value
     * class as what it holds ([VALUE_CLASS]); the Kotlin module, a value class by its `@JsonValue` function
     * ([VALUE_FUNCTION]), of which Jackson's own description of what it writes tells nothing; a converter
     * ([CONVERTER]); or a serializer of the value's own, the value itself among them ([OWN]).
     */
    enum class DeclaredBy { JSON_VALUE, VALUE_CLASS, VALUE_FUNCTION, CONVERTER, OWN }

    /**
     * A value written by a [serializer] no row classes, or one that cannot be read, [reason] saying which; [unreadable]
     * is true when the reader has no deserializer for [type] or only its placeholder `AbstractDeserializer`.
     */
    data class Unknown(
        override val type: JavaType,
        val serializer: String,
        val reason: String,
        val unreadable: Boolean = false,
    ) : WrittenNode {
        /** Whether it is of a type that Jackson would build ever deeper types of ([GrowingTypes]). */
        val isGrowing: Boolean get() = reason == GROWING

        companion object {
            const val GROWING = "a type whose arguments grow at each level"
        }
    }
}
