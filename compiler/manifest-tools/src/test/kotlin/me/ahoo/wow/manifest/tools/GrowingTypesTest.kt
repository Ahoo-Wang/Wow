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

import com.fasterxml.jackson.annotation.JsonAutoDetect
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIgnoreType
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.model.GrowingTypes
import me.ahoo.wow.manifest.tools.model.WrittenHierarchies
import me.ahoo.wow.manifest.tools.model.WrittenLookups
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.std.ToStringSerializer
import tools.jackson.databind.util.StdConverter
import java.util.Optional

/** Its arguments grow through its supertype, which holds it back under the supertype's argument. */
class GtThroughSuper<T> : GtSuper<List<T>>()

open class GtSuper<T> {
    val back: GtThroughSuper<T>? = null
}

/** Its arguments grow through its constructor's parameter only, which Jackson's reader reads. */
class GtThroughCreator<T>(@Suppress("UNUSED_PARAMETER") next: GtThroughCreator<List<T>>?)

/** Its arguments grow through a method a Jackson annotation marks, not a getter by name. */
class GtThroughAnnotated<T> {
    // Its declared type is the row; a field would hold the same type where the analysis reads it anyway.
    @Suppress("FunctionOnlyReturningConstant")
    @JsonProperty("next")
    fun following(): GtThroughAnnotated<Set<T>>? = null
}

/** Its arguments grow through a wildcard's bound. */
class GtThroughWildcard<T>(val next: List<GtThroughWildcard<out List<T>>>)

/** Its arguments grow through an array, held in an array: an array of its arguments at each level. */
class GtThroughArray<T>(val next: Array<GtThroughArray<Array<T>>>?)

/** Its arguments grow on a cycle through two other classes: the class that wraps them is the first, not the last. */
class GtCycleA<T>(val b: GtCycleB<List<T>>?)

class GtCycleB<T>(val c: GtCycleC<T>?)

class GtCycleC<T>(val a: GtCycleA<T>?)

/** A tree of nodes: recursive, its arguments none. */
class GtTree(val children: List<GtTree>)

/** Its arguments swap at each level, and come back. */
class GtSwap<A, B>(val next: GtSwap<B, A>?)

/** Its argument is fixed below the first level. */
class GtFixed<T>(val inner: GtFixed<List<String>>?)

/** A tree keyed by its own key type, its values its own type. */
class GtMapTree<K, V>(val children: Map<K, GtMapTree<K, V>>, val value: V?)

/** A recursive type read through a wildcard of its own argument. */
class GtOutTree<T>(val children: List<GtOutTree<out T>>)

/** Its own arguments grow only in a method Jackson does not read. */
class GtUnread<T>(val value: T?) {
    fun nested(): GtUnread<List<T>> = GtUnread(null)
}

/** Its own arguments grow only below a wildcard's lower bound, which Jackson reads as `Object`. */
class GtThroughLowerBound<T>(val sink: MutableList<in GtThroughLowerBound<List<T>>>)

/** Its own arguments grow through an `is…` method that returns no boolean, which Wow's JSON reads as a getter. */
class GtThroughIsMethod<T>(val value: T?) {
    fun isDeeper(): GtThroughIsMethod<List<T>>? = GtThroughIsMethod(null)
}

/** Its arguments grow only through a constructor Jackson never creates it by: not its creator, which is the primary. */
class GtSecondary<T>(val items: List<T>) {
    @Suppress("UNUSED_PARAMETER")
    constructor(pages: GtSecondary<List<T>>, flatten: Boolean) : this(emptyList())
}

/** Its arguments grow only through a property whose field is marked `@JsonIgnore`, which removes its getter too. */
class GtFieldIgnored<T>(val value: T?) {
    @JsonIgnore
    val deeper: GtFieldIgnored<List<T>>? = null
}

/** The same, by the class's own `@JsonIgnoreProperties`. */
@JsonIgnoreProperties("deeper")
class GtClassIgnored<T>(val value: T?) {
    val deeper: GtClassIgnored<List<T>>? = null
}

/** The same, left out by the class's own `@JsonIncludeProperties`. */
@JsonIncludeProperties("value")
class GtOnlyValue<T>(val value: T?) {
    val deeper: GtOnlyValue<List<T>>? = null
}

/** Its arguments grow only through a property of a type Jackson ignores wherever it is held (`@JsonIgnoreType`). */
class GtHoldsIgnoredType<T>(val value: T?) {
    val deeper: GtIgnoredKind<GtHoldsIgnoredType<List<T>>>? = null
}

@JsonIgnoreType
class GtIgnoredKind<X>(val value: X?)

/** Its arguments grow only through a private field that a Jackson annotation of no visibility marks. */
class GtIncluded<T>(val value: T?) {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private val memo: GtIncluded<List<T>>? = null

    fun memoized(): Boolean = memo != null
}

/** Its arguments grow through a private field its own `@JsonAutoDetect` makes visible. */
@JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
open class GtAutoDetected<T> {
    private var next: GtAutoDetected<List<T>>? = null

    fun hasNext(): Boolean = next != null
}

/** Its arguments grow through a private field, made a property by a mix-in only ([GtMixedInMixIn]). */
class GtMixedIn<T>(val value: T?) {
    private val next: GtMixedIn<List<T>>? = null

    fun hasNext(): Boolean = next != null
}

/** Its arguments grow only through its builder's property, which Jackson's reader reads; its writer writes none. */
@JsonDeserialize(builder = GtBuilt.Builder::class)
class GtBuilt<T>(val value: T?) {
    @JsonPOJOBuilder
    class Builder<T> {
        private var value: T? = null

        fun withValue(value: T?): Builder<T> = apply { this.value = value }

        // Its parameter's declared type is the row: the builder reads a deeper value and keeps none of it.
        @Suppress("UNUSED_PARAMETER")
        fun withNext(next: GtBuilt<List<T>>?): Builder<T> = this

        fun build(): GtBuilt<T> = GtBuilt(value)
    }
}

/** Its arguments grow only through the class its property is written `as`, a subclass nothing else names. */
class GtRefined<T>(
    val value: T?,
    @get:JsonSerialize(`as` = GtRefined::class)
    val next: GtRefinedBase<List<T>>?,
) : GtRefinedBase<T>

interface GtRefinedBase<T>

/** Its arguments grow only through the subtype its property lists for an interface that names none itself. */
class GtListed<T>(
    val value: T?,
    @field:JsonSubTypes(JsonSubTypes.Type(GtListed::class, name = "listed"))
    val next: GtListedBase<List<T>>?,
) : GtListedBase<T>

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
interface GtListedBase<T>

/** Its arguments grow only through a property written and read by serializers of its own: none deeper is built. */
class GtWrittenWhole<T>(
    val value: T?,
    @get:JsonSerialize(using = ToStringSerializer::class)
    @param:JsonDeserialize(using = GtWholeReader::class)
    val next: GtWrittenWhole<List<T>>?,
)

/** The same through a list whose elements a property writes and reads by serializers of its own (`contentUsing`). */
class GtElementsWhole<T>(
    val value: T?,
    @get:JsonSerialize(contentUsing = ToStringSerializer::class)
    @param:JsonDeserialize(contentUsing = GtElementReader::class)
    val next: List<GtElementsWhole<List<T>>>,
)

class GtElementReader : ValueDeserializer<GtElementsWhole<*>>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): GtElementsWhole<*> =
        GtElementsWhole<String>(null, emptyList()).also { p.skipChildren() }
}

class GtWholeReader : ValueDeserializer<GtWrittenWhole<*>>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): GtWrittenWhole<*> =
        GtWrittenWhole<String>(null, null).also { p.skipChildren() }
}

/** Grown only through a getter the reader ignores (`allowGetters`): the writer writes it, the walk goes on to it. */
@JsonIgnoreProperties(value = ["next"], allowGetters = true)
class GtWrittenOnly<T>(val value: T?) {
    val next: GtWrittenOnly<List<T>>?
        get() = null
}

/** Written whole by a serializer of its property's own, read by the reader's own reader of its type: grown so. */
class GtWrittenOnlyWhole<T>(
    val value: T?,
    @get:JsonSerialize(using = ToStringSerializer::class)
    val next: GtWrittenOnlyWhole<List<T>>?,
)

/** A concrete class read `as` its subclass, through which it grows: the walk never takes the class it is read as. */
@JsonDeserialize(`as` = GtReadAsSub.Sub::class)
open class GtReadAsSub<T>(val value: T?) {
    class Sub<T>(value: T?, val next: GtReadAsSub<List<T>>?) : GtReadAsSub<T>(value)
}

/** An `Optional` only read, whose content its property reads by a deserializer of its own: read whole, not grown. */
class GtReadRefWhole<T>(val value: T?) {
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @set:JsonDeserialize(contentUsing = GtRefReader::class)
    var next: Optional<GtReadRefWhole<List<T>>> = Optional.empty()
}

class GtRefReader : ValueDeserializer<GtReadRefWhole<*>>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): GtReadRefWhole<*> =
        GtReadRefWhole<String>(null).also { p.skipChildren() }
}

/** A list Jackson writes and reads as a bean (`Shape.POJO`): its arguments grow through its own property. */
@JsonFormat(shape = JsonFormat.Shape.POJO)
open class GtPage<T> : ArrayList<T>() {
    var next: GtPage<List<T>>? = null
}

/** A concrete class that lists a subtype but has no type id: the walk never takes the subtype it would grow through. */
@JsonSubTypes(JsonSubTypes.Type(GtSubNode::class))
open class GtBaseNode<T>(val value: T?)

class GtSubNode<T>(value: T?, val next: GtBaseNode<List<T>>?) : GtBaseNode<T>(value)

/** A concrete class with a type id, grown through the subtype it lists: the walk takes a union of both. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(JsonSubTypes.Type(GtTypedSub::class, name = "sub"))
open class GtTypedBase<T>(val value: T?)

class GtTypedSub<T>(value: T?, val next: GtTypedBase<List<T>>?) : GtTypedBase<T>(value)

/** Grown only through properties written and read by converters of their own: a value's, a list's elements'. */
class GtConverted<T>(
    val value: T?,
    @get:JsonSerialize(converter = GtToText::class)
    @param:JsonDeserialize(converter = GtFromText::class)
    val next: GtConverted<List<T>>?,
    @get:JsonSerialize(contentConverter = GtToText::class)
    @param:JsonDeserialize(contentConverter = GtFromText::class)
    val nexts: List<GtConverted<List<T>>>,
)

class GtToText : StdConverter<Any, String>() {
    override fun convert(value: Any): String = "converted"
}

class GtFromText : StdConverter<String, GtConverted<*>>() {
    override fun convert(value: String): GtConverted<*> = GtConverted<String>(null, null, emptyList())
}

/** Grown only through the class its property is read `as`, a subclass nothing else names. */
class GtReadRefined<T>(
    val value: T?,
    @param:JsonDeserialize(`as` = GtReadRefined::class)
    val next: GtReadRefinedBase<List<T>>?,
) : GtReadRefinedBase<T>

interface GtReadRefinedBase<T>

/** Grown only through a property of a type a mapper's configuration may ignore ([GtOverriddenKind]). */
class GtHoldsOverridden<T>(val value: T?) {
    val deeper: GtOverriddenKind<GtHoldsOverridden<List<T>>>? = null
}

class GtOverriddenKind<X>(val value: X?)

/** Grown through an `Optional` whose content its property writes by a serializer of its own, read nowhere. */
class GtRefWhole<T>(val value: T?) {
    @get:JsonSerialize(contentUsing = ToStringSerializer::class)
    val next: Optional<GtRefWhole<List<T>>>
        get() = Optional.empty()
}

/** As [GtRefWhole], its `next` ignored by the reader (`allowGetters`): grown through what the writer writes only. */
@JsonIgnoreProperties(value = ["next"], allowGetters = true)
class GtRefWrittenOnly<T>(val value: T?) {
    @get:JsonSerialize(contentUsing = ToStringSerializer::class)
    val next: Optional<GtRefWrittenOnly<List<T>>>
        get() = Optional.empty()
}

/** Grown through a creator parameter of an ignored type: the writer leaves it out, the reader reads it. */
class GtCreatesIgnoredType<T>(val value: T?, val deeper: GtIgnoredKind<GtCreatesIgnoredType<List<T>>>?)

abstract class GtMixedInMixIn {
    @field:JsonProperty("next")
    private val next: Any? = null
}

/**
 * Which classes grow is told from what Jackson reads of them ([GrowingTypes]): a cycle of type parameters along which
 * an argument is wrapped, through the class itself, another class, a supertype's member or a class it is read as. A
 * recursive type whose arguments stay, swap or are fixed does not grow, nor does a class that only holds one that
 * does, nor one whose arguments grow only in a member Jackson does not read (a private field, an ignored property, a
 * method of no getter's name, a lower bound, a constructor that is not the creator, a supertype's argument), as the
 * mappers' own configuration says.
 */
class GrowingTypesTest {
    @ParameterizedTest
    @MethodSource("rows")
    fun `a class grows where a cycle of what Jackson reads of it wraps an argument`(type: Class<*>, grows: Boolean) {
        growingTypes().isGrowing(type).assert().describedAs(type.name).isEqualTo(grows)
    }

    @Test
    fun `a member a mix-in of the mapper's makes a property grows the class, and only with that mix-in`() {
        val mixed = StateJson.mapper.rebuild().addMixIn(GtMixedIn::class.java, GtMixedInMixIn::class.java).build()
        growingTypes(mixed).isGrowing(GtMixedIn::class.java).assert().isTrue()
        growingTypes().isGrowing(GtMixedIn::class.java).assert().isFalse()
    }

    @Test
    fun `a class a module of the writer's writes whole does not grow, and grows without that module`() {
        val written = StateJson.mapper.rebuild()
            .addModule(SimpleModule().addSerializer(GtAutoDetected::class.java, ToStringSerializer.instance))
            .build()
        growingTypes(written).isGrowing(GtAutoDetected::class.java).assert().isFalse()
        growingTypes().isGrowing(GtAutoDetected::class.java).assert().isTrue()
    }

    @Test
    fun `a property of a type the mappers' configuration ignores grows no class`() {
        val ignoring = StateJson.mapper.rebuild()
            .withConfigOverride(GtOverriddenKind::class.java) { it.setIsIgnoredType(true) }
            .build()
        growingTypes(ignoring).isGrowing(GtHoldsOverridden::class.java).assert().isFalse()
    }

    @Test
    fun `a class judged after another that reaches it gets the same answer`() {
        val types = growingTypes()
        types.isGrowing(WoDeepHolder::class.java).assert().isFalse()
        types.isGrowing(WoDeep::class.java).assert().isTrue()
        types.isGrowing(WoGrowsB::class.java).assert().isTrue()
        types.isGrowing(WoGrowsA::class.java).assert().isTrue()
    }

    companion object {
        /** The check as a walk of what [writer] writes and [reader] reads holds it. */
        internal fun growingTypes(writer: JsonMapper = StateJson.mapper, reader: JsonMapper = writer): GrowingTypes {
            val writing = writer._serializationContext()
            val reading = reader._deserializationContext()
            val lookups = WrittenLookups(writer, reader, writing, reading)
            return GrowingTypes(writing, reading, WrittenHierarchies(writing, reading), writer, lookups)
        }

        @JvmStatic
        fun rows(): List<Arguments> = (typeRows() + memberRows()).map { (type, grows) -> Arguments.of(type, grows) }

        /** Through the types' own declarations: arguments, supertypes, creators, the classes written and read as. */
        private fun typeRows() = listOf(
            WmDeep::class.java to true,
            WoDeep::class.java to true,
            WoGrowsA::class.java to true,
            WoGrowsB::class.java to true,
            GtThroughSuper::class.java to true,
            // It holds one that grows (GtThroughSuper), as WoDeepHolder does, and none of its own arguments grows.
            GtSuper::class.java to false,
            GtThroughCreator::class.java to true,
            GtThroughAnnotated::class.java to true,
            GtThroughWildcard::class.java to true,
            GtThroughArray::class.java to true,
            // On the cycle, though the argument it passes on is its own as it is.
            GtCycleC::class.java to true,
            WoNode::class.java to false,
            GtTree::class.java to false,
            GtSwap::class.java to false,
            GtFixed::class.java to false,
            GtMapTree::class.java to false,
            GtOutTree::class.java to false,
            GtThroughIsMethod::class.java to true,
            GtUnread::class.java to false,
            GtThroughLowerBound::class.java to false,
            UrPrivatelyGrowing::class.java to false,
            UrIgnoredDeeper::class.java to false,
            WoDeepHolder::class.java to false,
            WoWrittenAsDeep::class.java to false,
            WmChain::class.java to false,
            // Through the classes it is written and read as: its subclass, the class it is read `as`.
            WoNest::class.java to true,
            WoNest.Leaf::class.java to true,
            WoNestOf::class.java to true,
            WoNestImpl::class.java to true,
            GtAutoDetected::class.java to true,
        )

        /** Through what Jackson's writing and reading of a member finds there, or leaves out. */
        private fun memberRows() = listOf(
            // Through what only Jackson's reading of a member finds: a builder's, a refined type's, a listed subtype's.
            GtBuilt::class.java to true,
            GtRefined::class.java to true,
            GtListed::class.java to true,
            GtReadRefined::class.java to true,
            // Through a list's own property where Jackson writes the list as a bean; a written reference whose content
            // its property writes by a serializer of its own does not grow (#8096 item 6).
            GtPage::class.java to true,
            GtRefWhole::class.java to false,
            GtRefWrittenOnly::class.java to false,
            // Read only, and read whole by its property's contentUsing: neither writer nor reader descends into it.
            GtReadRefWhole::class.java to false,
            // Through a property read by the reader's own reader of its type, though written whole.
            GtWrittenOnlyWhole::class.java to true,
            GtWrittenOnly::class.java to true,
            GtHoldsOverridden::class.java to true,
            // Not through a subtype of a class without a type id, which the walk never takes.
            GtBaseNode::class.java to false,
            GtTypedBase::class.java to true,
            GtReadAsSub::class.java to false,
            GtSecondary::class.java to false,
            GtFieldIgnored::class.java to false,
            GtClassIgnored::class.java to false,
            GtOnlyValue::class.java to false,
            GtHoldsIgnoredType::class.java to false,
            GtCreatesIgnoredType::class.java to true,
            GtIncluded::class.java to false,
            // Written whole: by serializers of a property's own (writer and reader), or by its class's own.
            GtWrittenWhole::class.java to false,
            GtElementsWhole::class.java to false,
            GtConverted::class.java to false,
            WoCoded::class.java to false,
            WoValued::class.java to false,
            JavaSupplied::class.java to false,
            JavaIsDeeper::class.java to false,
        )
    }
}
