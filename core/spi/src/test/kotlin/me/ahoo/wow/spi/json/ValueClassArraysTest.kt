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

package me.ahoo.wow.spi.json

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.DatabindException
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.ser.jdk.ObjectArraySerializer
import tools.jackson.databind.ser.jdk.StringArraySerializer
import tools.jackson.databind.util.StdConverter
import tools.jackson.module.kotlin.readValue

/**
 * Arrays of `@JvmInline value class` values carrying a property-level `@JsonTypeInfo` / `@JsonSubTypes` (#11200):
 * elements write and read back with their type ids, matching `List<ValueClass>` and `Map<String, ValueClass>`,
 * including nullable elements, empty arrays, generic value classes, nested containers, value-class subtypes, and
 * value classes holding arrays, across `WowJson`, `StateJson`, and `CommandBodyJson`. Also verifies Jackson
 * `staticTyping` parity (converters, `typing = STATIC`, `typing = DYNAMIC`, `USE_STATIC_TYPING`) and property-level
 * annotations on ordinary polymorphic arrays against `List`.
 */
class ValueClassArraysTest {
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Typed {
        @JsonTypeName("one")
        data class One(val x: Int) : Typed
    }

    sealed interface Bare
    data class Small(val a: Int) : Bare
    data class Large(val b: Int) : Bare

    @JvmInline
    value class Listed(val all: List<Typed>) : Bare

    @Target(AnnotationTarget.FIELD)
    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "k")
    @JsonSubTypes(
        JsonSubTypes.Type(Small::class, name = "small"),
        JsonSubTypes.Type(Large::class, name = "large"),
        JsonSubTypes.Type(Listed::class, name = "listed"),
    )
    annotation class Sized

    @JvmInline
    value class BareTender(val bare: Bare)

    @JvmInline
    value class OverBareTender(val tender: BareTender)

    @JvmInline
    value class Box<T>(val value: T)

    @JvmInline
    value class BareSeveral(val all: List<Bare>)

    @JvmInline
    value class BareTenders(val all: List<BareTender>)

    @JvmInline
    value class BareLines(val all: List<Bare>) : List<Bare> by all

    @JvmInline
    value class BareArray(val all: Array<BareTender>)

    @JvmInline
    value class Values<T>(val all: List<T>)

    data class Given<T>
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: T)

    @Target(AnnotationTarget.FIELD)
    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    @JsonSubTypes(JsonSubTypes.Type(Given::class, name = "given"))
    annotation class Named

    open class LineView(val sku: String)
    class PricedLine(sku: String, val cost: Int) : LineView(sku)

    class ToLineArray : StdConverter<ArrayOrder, Array<LineView>>() {
        override fun convert(value: ArrayOrder): Array<LineView> = arrayOf(PricedLine(value.sku, value.cost))
    }

    class ToLineList : StdConverter<ListOrder, List<LineView>>() {
        override fun convert(value: ListOrder): List<LineView> = listOf(PricedLine(value.sku, value.cost))
    }

    class ToTypedArray : StdConverter<TypedOrder, Array<Typed>>() {
        override fun convert(value: TypedOrder): Array<Typed> = arrayOf(Typed.One(value.x))
    }

    @JsonSerialize(converter = ToLineArray::class)
    class ArrayOrder(val sku: String, val cost: Int)

    @JsonSerialize(converter = ToLineList::class)
    class ListOrder(val sku: String, val cost: Int)

    @JsonSerialize(converter = ToTypedArray::class)
    class TypedOrder(val x: Int)

    @JsonSerialize(typing = JsonSerialize.Typing.DYNAMIC)
    interface DynamicHeld {
        val holder: String
    }

    class DynamicCard(override val holder: String, val number: String) : DynamicHeld

    class OfTenders(@field:Sized val items: Array<BareTender>)
    class OfNullableTenders(@field:Sized val items: Array<BareTender?>)
    class OfNonNullContentTenders(
        @field:Sized
        @field:JsonInclude(content = JsonInclude.Include.NON_NULL)
        val items: Array<BareTender?>,
    )
    class OfOverTenders(@field:Sized val items: Array<OverBareTender>)
    class OfBoxes(@field:Sized val items: Array<Box<Bare>>)
    class OfNullableBoxes(@field:Sized val items: Array<Box<Bare>?>)
    class OfNonNullContentBoxes(
        @field:Sized
        @field:JsonInclude(content = JsonInclude.Include.NON_NULL)
        val items: Array<Box<Bare>?>,
    )
    class OfNonEmptyContentBoxes(
        @field:Sized
        @field:JsonInclude(content = JsonInclude.Include.NON_EMPTY)
        val items: Array<Box<Bare>?>,
    )
    class OfSeverals(@field:Sized val items: Array<BareSeveral>)
    class OfTendersAll(@field:Sized val items: Array<BareTenders>)
    class OfLines(@field:Sized val items: Array<BareLines>)
    class OfBareArray(@field:Sized val items: BareArray)
    class OfBareSubtypes(@field:Sized val items: Array<Bare>)
    class OfGivenAny(@field:Named val items: Array<Given<Values<Any>>>)
    class OfUnwrappedSingle(
        @field:Sized
        @field:JsonFormat(with = [JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED])
        val items: Array<BareTender>,
    )
    class OfNestedArrays(@field:Sized val items: Array<Array<BareTender>>)
    class OfNestedGenericArrays(@field:Sized val items: Array<Array<Box<Bare>>>)
    class OfNestedTypedGenericArrays(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
        val items: Array<Array<Box<Typed>>>,
    )
    class OfNestedTypedGenericLists(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
        val items: List<List<Box<Typed>>>,
    )
    class OfStaticLines(@field:JsonSerialize(typing = JsonSerialize.Typing.STATIC) val items: Array<LineView>)
    class OfStaticLinesList(@field:JsonSerialize(typing = JsonSerialize.Typing.STATIC) val items: List<LineView>)
    class OfDynamicLines(val items: Array<LineView>)
    class OfDynamicLinesList(val items: List<LineView>)
    class OfStaticDynamicHeld(
        @field:JsonSerialize(typing = JsonSerialize.Typing.STATIC)
        val items: Array<DynamicHeld>,
    )
    class OfStaticDynamicHeldList(
        @field:JsonSerialize(typing = JsonSerialize.Typing.STATIC)
        val items: List<DynamicHeld>,
    )
    class OfDynamicHeld(val items: Array<DynamicHeld>)
    class OfDynamicHeldList(val items: List<DynamicHeld>)

    class OfPolymorphicUnwrappedArray(
        @field:Sized
        @field:JsonFormat(with = [JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED])
        val items: Array<Bare>,
    )
    class OfPolymorphicUnwrappedList(
        @field:Sized
        @field:JsonFormat(with = [JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED])
        val items: List<Bare>,
    )
    class OfPolymorphicIgnoredArray(
        @field:Sized
        @field:JsonIgnoreProperties("a")
        val items: Array<Bare>,
    )
    class OfPolymorphicIgnoredList(
        @field:Sized
        @field:JsonIgnoreProperties("a")
        val items: List<Bare>,
    )
    class OfPolymorphicNonNullArray(
        @field:Sized
        @field:JsonInclude(content = JsonInclude.Include.NON_NULL)
        val items: Array<Bare?>,
    )
    class OfPolymorphicNonNullList(
        @field:Sized
        @field:JsonInclude(content = JsonInclude.Include.NON_NULL)
        val items: List<Bare?>,
    )

    class FailingBare : Bare {
        val broken: String
            get() = error("boom")
    }

    private val small = Small(1)
    private val large = Large(2)
    private val listed = Listed(listOf(Typed.One(3)))
    private val smallJson = """{"k":"small","a":1}"""
    private val largeJson = """{"k":"large","b":2}"""
    private val listedJson = """["listed",[{"type":"one","x":3}]]"""

    private val mappers: List<Pair<String, JsonMapper>> = listOf(
        "WowJson" to WowJson.mapper,
        "StateJson" to StateJson.mapper,
    )

    @Test
    fun `array of value classes with property-level JsonTypeInfo round-trips across all mappers`() {
        val holder = OfTenders(arrayOf(BareTender(small), BareTender(large), BareTender(listed)))
        val expected = WowJson.mapper.readTree("""{"items":[$smallJson,$largeJson,$listedJson]}""")
        mappers.forEach { (name, mapper) ->
            val json = mapper.writeValueAsString(holder)
            mapper.readTree(json).assert().describedAs(name).isEqualTo(expected)
            val back = mapper.readValue<OfTenders>(json)
            back.items.toList().assert().describedAs(name)
                .containsExactly(BareTender(small), BareTender(large), BareTender(listed))

            val empty = OfTenders(emptyArray())
            val emptyJson = mapper.writeValueAsString(empty)
            emptyJson.assert().describedAs("$name empty").isEqualTo("""{"items":[]}""")
            mapper.readValue<OfTenders>(emptyJson).items.assert().describedAs("$name empty").isEmpty()
        }
        val commandJson = CommandBodyJson.text(holder)
        WowJson.mapper.readTree(commandJson).assert().describedAs("CommandBodyJson").isEqualTo(expected)
        WowJson.mapper.readValue<OfTenders>(commandJson).items.toList().assert().describedAs("CommandBodyJson")
            .containsExactly(BareTender(small), BareTender(large), BareTender(listed))
    }

    @Test
    fun `array of nullable value classes preserves nulls and honours JsonInclude content NON_NULL`() {
        val mapper = WowJson.mapper
        val filtering = mapper.rebuild().enable(SerializationFeature.APPLY_JSON_INCLUDE_FOR_CONTAINERS).build()
        val nullable = OfNullableTenders(arrayOf(BareTender(small), null, BareTender(large)))
        val json = mapper.writeValueAsString(nullable)
        mapper.readTree(json).assert().isEqualTo(mapper.readTree("""{"items":[$smallJson,null,$largeJson]}"""))
        mapper.readValue<OfNullableTenders>(json).items.toList().assert()
            .containsExactly(BareTender(small), null, BareTender(large))

        val filtered = OfNonNullContentTenders(arrayOf(BareTender(small), null, BareTender(large)))
        val filteredJson = filtering.writeValueAsString(filtered)
        filtering.readTree(filteredJson).assert().isEqualTo(filtering.readTree("""{"items":[$smallJson,$largeJson]}"""))

        val unwrapped = OfUnwrappedSingle(arrayOf(BareTender(small)))
        mapper.readTree(mapper.writeValueAsString(unwrapped)).assert()
            .isEqualTo(mapper.readTree("""{"items":$smallJson}"""))
    }

    @Test
    fun `array of generic value classes keeps type arguments and property-level JsonTypeInfo`() {
        val mapper = WowJson.mapper
        val filtering = mapper.rebuild().enable(SerializationFeature.APPLY_JSON_INCLUDE_FOR_CONTAINERS).build()
        val boxes = OfBoxes(arrayOf(Box(small), Box(large), Box(listed)))
        val json = mapper.writeValueAsString(boxes)
        mapper.readTree(json).assert()
            .isEqualTo(mapper.readTree("""{"items":[$smallJson,$largeJson,$listedJson]}"""))
        mapper.readValue<OfBoxes>(json).items.toList().assert()
            .containsExactly(Box(small), Box(large), Box(listed))

        val nullableBoxes = OfNullableBoxes(arrayOf(Box(small), null, Box(large)))
        val nullableJson = mapper.writeValueAsString(nullableBoxes)
        mapper.readTree(nullableJson).assert()
            .isEqualTo(mapper.readTree("""{"items":[$smallJson,null,$largeJson]}"""))
        mapper.readValue<OfNullableBoxes>(nullableJson).items.toList().assert()
            .containsExactly(Box(small), null, Box(large))

        val filteredBoxes = OfNonNullContentBoxes(arrayOf(Box(small), null, Box(large)))
        val filteredJson = filtering.writeValueAsString(filteredBoxes)
        filtering.readTree(filteredJson).assert()
            .isEqualTo(filtering.readTree("""{"items":[$smallJson,$largeJson]}"""))

        val nonEmptyBoxes = OfNonEmptyContentBoxes(arrayOf(Box(small), null, Box(Listed(emptyList())), Box(large)))
        val nonEmptyJson = filtering.writeValueAsString(nonEmptyBoxes)
        filtering.readTree(nonEmptyJson).assert()
            .isEqualTo(filtering.readTree("""{"items":[$smallJson,$largeJson]}"""))

        // Generic typed array errors preserve array element path context (field + index) via wrapAndThrow.
        val thrown = assertThrows<DatabindException> {
            mapper.writeValueAsString(OfBoxes(arrayOf(Box(small), Box(FailingBare()))))
        }
        thrown.message.assert().contains("boom")
        thrown.path.any { it.propertyName == "items" }.assert().isTrue()
        thrown.path.any { it.index == 1 }.assert().isTrue()
    }

    @Test
    fun `nested value classes, containers, value-class arrays, subtypes and JsonValue elements round-trip`() {
        val mapper = WowJson.mapper

        val over = OfOverTenders(arrayOf(OverBareTender(BareTender(small))))
        val overJson = mapper.writeValueAsString(over)
        mapper.readTree(overJson).assert().isEqualTo(mapper.readTree("""{"items":[$smallJson]}"""))
        mapper.readValue<OfOverTenders>(overJson).items.toList().assert()
            .containsExactly(OverBareTender(BareTender(small)))

        val severals = OfSeverals(arrayOf(BareSeveral(listOf(small, large))))
        val severalsJson = mapper.writeValueAsString(severals)
        mapper.readTree(severalsJson).assert().isEqualTo(mapper.readTree("""{"items":[[$smallJson,$largeJson]]}"""))
        mapper.readValue<OfSeverals>(severalsJson).items.toList().assert()
            .containsExactly(BareSeveral(listOf(small, large)))

        val all = OfTendersAll(arrayOf(BareTenders(listOf(BareTender(small)))))
        val allJson = mapper.writeValueAsString(all)
        mapper.readTree(allJson).assert().isEqualTo(mapper.readTree("""{"items":[[$smallJson]]}"""))
        mapper.readValue<OfTendersAll>(allJson).items.toList().assert()
            .containsExactly(BareTenders(listOf(BareTender(small))))

        val lines = OfLines(arrayOf(BareLines(listOf(small))))
        val linesJson = mapper.writeValueAsString(lines)
        mapper.readTree(linesJson).assert().isEqualTo(mapper.readTree("""{"items":[[$smallJson]]}"""))
        mapper.readValue<OfLines>(linesJson).items.toList().assert()
            .containsExactly(BareLines(listOf(small)))

        val bareArray = OfBareArray(BareArray(arrayOf(BareTender(small), BareTender(large))))
        val bareArrayJson = mapper.writeValueAsString(bareArray)
        mapper.readTree(bareArrayJson).assert().isEqualTo(mapper.readTree("""{"items":[$smallJson,$largeJson]}"""))
        mapper.readValue<OfBareArray>(bareArrayJson).items.all.toList().assert()
            .containsExactly(BareTender(small), BareTender(large))

        val subtypes = OfBareSubtypes(arrayOf(small, listed))
        val subtypesJson = mapper.writeValueAsString(subtypes)
        mapper.readTree(subtypesJson).assert().isEqualTo(mapper.readTree("""{"items":[$smallJson,$listedJson]}"""))
        mapper.readValue<OfBareSubtypes>(subtypesJson).items.toList().assert().containsExactly(small, listed)

        val any = Given(Values<Any>(listOf(mapOf("k" to "x"), 5_000_000_000L)))
        val given = OfGivenAny(arrayOf(any))
        val givenJson = mapper.writeValueAsString(given)
        mapper.readTree(givenJson).assert()
            .isEqualTo(mapper.readTree("""{"items":[["given",[{"k":"x"},5000000000]]]}"""))
        mapper.readValue<OfGivenAny>(givenJson).items.toList().assert().containsExactly(any)

        // An array within an array puts the property's type id on the inner array, never on grandchildren.
        val nested = OfNestedArrays(arrayOf(arrayOf(BareTender(small))))
        val nestedJson = mapper.writeValueAsString(nested)
        nestedJson.assert().contains("""{"a":1}""").doesNotContain(""""k"""")
        val nestedGeneric = OfNestedGenericArrays(arrayOf(arrayOf(Box(small))))
        mapper.writeValueAsString(nestedGeneric).assert().contains("""{"a":1}""").doesNotContain(""""k"""")

        // Nested generic arrays keep inner generic type arguments (e.g. class-level type id on Typed), matching List.
        val nestedTypedArray = OfNestedTypedGenericArrays(arrayOf(arrayOf(Box(Typed.One(3)))))
        val nestedTypedList = OfNestedTypedGenericLists(listOf(listOf(Box(Typed.One(3)))))
        val nestedTypedArrayJson = mapper.writeValueAsString(nestedTypedArray)
        val nestedTypedListJson = mapper.writeValueAsString(nestedTypedList)
        nestedTypedArrayJson.assert().contains(""""type":"one"""").contains(""""x":3""")
        nestedTypedListJson.assert().contains(""""type":"one"""").contains(""""x":3""")
    }

    @Test
    fun `ordinary polymorphic arrays match List for property-level JsonFormat, JsonIgnoreProperties and JsonInclude`() {
        val mapper = WowJson.mapper
        val filtering = mapper.rebuild().enable(SerializationFeature.APPLY_JSON_INCLUDE_FOR_CONTAINERS).build()

        mapper.readTree(mapper.writeValueAsString(OfPolymorphicUnwrappedArray(arrayOf(small))))
            .assert()
            .isEqualTo(mapper.readTree(mapper.writeValueAsString(OfPolymorphicUnwrappedList(listOf(small)))))
            .isEqualTo(mapper.readTree("""{"items":$smallJson}"""))

        mapper.readTree(mapper.writeValueAsString(OfPolymorphicIgnoredArray(arrayOf(small))))
            .assert()
            .isEqualTo(mapper.readTree(mapper.writeValueAsString(OfPolymorphicIgnoredList(listOf(small)))))
            .isEqualTo(mapper.readTree("""{"items":[{"k":"small"}]}"""))

        filtering.readTree(filtering.writeValueAsString(OfPolymorphicNonNullArray(arrayOf(small, null, large))))
            .assert()
            .isEqualTo(
                filtering.readTree(filtering.writeValueAsString(OfPolymorphicNonNullList(listOf(small, null, large)))),
            )
            .isEqualTo(filtering.readTree("""{"items":[$smallJson,$largeJson]}"""))
    }

    @Test
    fun `object array writer preserves Jackson static typing, converters, dynamic overrides, and resolved context`() {
        val mapper = WowJson.mapper
        val staticMapper = mapper.rebuild().enable(MapperFeature.USE_STATIC_TYPING).build()

        // Root polymorphic array keeps class-level type id.
        val typedArray = arrayOf<Typed>(Typed.One(7))
        val typedJson = mapper.writeValueAsString(typedArray)
        mapper.readTree(typedJson).assert().isEqualTo(mapper.readTree("""[{"type":"one","x":7}]"""))
        mapper.readValue<Array<Typed>>(typedJson).toList().assert().containsExactly(Typed.One(7))

        // Class-level @JsonSerialize(converter = ...) keeps Jackson's forced static typing (and class-level type id).
        val converterMapper = mapper.rebuild().build()
        converterMapper.writeValueAsString(ArrayOrder("a", 5)).assert()
            .isEqualTo(converterMapper.writeValueAsString(ListOrder("a", 5)))
            .isEqualTo("""[{"sku":"a"}]""")
        converterMapper.readTree(converterMapper.writeValueAsString(TypedOrder(9))).assert()
            .isEqualTo(converterMapper.readTree("""[{"type":"one","x":9}]"""))

        // Non-final element type distinguishes STATIC vs default dynamic vs USE_STATIC_TYPING, matching List.
        // Separate mapper instances avoid Jackson's SerializerCache sharing ArrayType keys across _asStatic flags.
        val priced = PricedLine("a", 5)
        val staticPropMapper = mapper.rebuild().build()
        staticPropMapper.writeValueAsString(OfStaticLines(arrayOf(priced))).assert()
            .isEqualTo(staticPropMapper.writeValueAsString(OfStaticLinesList(listOf(priced))))
            .isEqualTo("""{"items":[{"sku":"a"}]}""")
        val dynamicPropMapper = mapper.rebuild().build()
        dynamicPropMapper.writeValueAsString(OfDynamicLines(arrayOf(priced))).assert()
            .isEqualTo(dynamicPropMapper.writeValueAsString(OfDynamicLinesList(listOf(priced))))
            .isEqualTo("""{"items":[{"sku":"a","cost":5}]}""")
        staticMapper.writeValueAsString(OfDynamicLines(arrayOf(priced))).assert()
            .isEqualTo(staticMapper.writeValueAsString(OfDynamicLinesList(listOf(priced))))
            .isEqualTo("""{"items":[{"sku":"a"}]}""")

        // @JsonSerialize(typing = DYNAMIC) on element class matches List across Jackson 3.1.x and 3.2.x.
        val card = DynamicCard("h", "n")
        val dynamicHeldMapper = mapper.rebuild().build()
        dynamicHeldMapper.writeValueAsString(OfStaticDynamicHeld(arrayOf(card))).assert()
            .isEqualTo(dynamicHeldMapper.writeValueAsString(OfStaticDynamicHeldList(listOf(card))))
        staticMapper.writeValueAsString(OfDynamicHeld(arrayOf(card))).assert()
            .isEqualTo(staticMapper.writeValueAsString(OfDynamicHeldList(listOf(card))))

        // Standard String[] stays StringArraySerializer; Writer preserves _withResolved identity checks.
        val context = mapper._serializationContext()
        context.findValueSerializer(mapper.typeFactory.constructArrayType(String::class.java))
            .assert().isInstanceOf(StringArraySerializer::class.java)
        val stock = ObjectArraySerializer(
            mapper.constructType(BareTender::class.java),
            false,
            null,
            null,
        )
        val writer = ObjectArrayWriters.Writer(stock)
        writer._withResolved(null, null, null, false).assert().isSameAs(writer)
        writer._withResolved(null, true, null, false).assert().isNotSameAs(writer)
        writer._withResolved(null, null, "x", false).assert().isNotSameAs(writer)
        writer._withResolved(null, null, null, true).assert().isNotSameAs(writer)
    }
}
