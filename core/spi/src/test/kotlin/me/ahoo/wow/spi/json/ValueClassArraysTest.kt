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
import tools.jackson.databind.ser.std.ToStringSerializer
import tools.jackson.module.kotlin.readValue

/**
 * Arrays of `@JvmInline value class` values carrying a property-level `@JsonTypeInfo` / `@JsonSubTypes` (#11200):
 * elements write and read back with their type ids, matching `List<ValueClass>` and `Map<String, ValueClass>`,
 * including nullable elements, empty arrays, generic value classes, nested containers, value-class subtypes, and
 * value classes holding arrays, across `WowJson`, `StateJson`, and `CommandBodyJson`.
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
    class OfStaticTyping(@field:JsonSerialize(typing = JsonSerialize.Typing.STATIC) val items: Array<Small>)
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

        // Generic typed array errors preserve array element path context via wrapAndThrow.
        assertThrows<DatabindException> {
            mapper.writeValueAsString(OfBoxes(arrayOf(Box(FailingBare()))))
        }.message.assert().contains("boom")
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
    }

    @Test
    fun `object array writer preserves static typing, custom string arrays, and resolved context`() {
        val mapper = WowJson.mapper
        val typedArray = arrayOf<Typed>(Typed.One(7))
        val typedJson = mapper.writeValueAsString(typedArray)
        mapper.readTree(typedJson).assert().isEqualTo(mapper.readTree("""[{"type":"one","x":7}]"""))
        mapper.readValue<Array<Typed>>(typedJson).toList().assert().containsExactly(Typed.One(7))

        val staticMapper = mapper.rebuild().enable(MapperFeature.USE_STATIC_TYPING).build()
        staticMapper.writeValueAsString(OfStaticTyping(arrayOf(small))).assert().isEqualTo("""{"items":[{"a":1}]}""")
        mapper.writeValueAsString(OfStaticTyping(arrayOf(small))).assert().isEqualTo("""{"items":[{"a":1}]}""")

        val stdStringArray = ObjectArrayWriters.findArraySerializer(
            config = mapper.serializationConfig(),
            type = mapper.typeFactory.constructArrayType(String::class.java),
            beanDescRef = null,
            formatOverrides = null,
            elementTypeSerializer = null,
            elementValueSerializer = ToStringSerializer.instance,
        )
        stdStringArray.assert().isNull()

        val customStringArray = ObjectArrayWriters.findArraySerializer(
            config = mapper.serializationConfig(),
            type = mapper.typeFactory.constructArrayType(String::class.java),
            beanDescRef = null,
            formatOverrides = null,
            elementTypeSerializer = null,
            elementValueSerializer = object : tools.jackson.databind.ValueSerializer<Any>() {
                override fun serialize(
                    value: Any,
                    gen: tools.jackson.core.JsonGenerator,
                    ctxt: tools.jackson.databind.SerializationContext,
                ) {
                    gen.writeString(value.toString())
                }
            },
        )
        customStringArray.assert().isInstanceOf(ObjectArrayWriters.Writer::class.java)

        val writer = ObjectArrayWriters.Writer(
            mapper.constructType(BareTender::class.java),
            staticTyping = false,
            vts = null,
            elementSerializer = null,
        )
        writer._withResolved(null, null, null, false).assert().isSameAs(writer)
        writer._withResolved(null, true, null, false).assert().isNotSameAs(writer)
        writer._withResolved(null, null, "x", false).assert().isNotSameAs(writer)
        writer._withResolved(null, null, null, true).assert().isNotSameAs(writer)
    }
}
