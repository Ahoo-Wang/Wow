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
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer
import tools.jackson.databind.type.TypeFactory
import tools.jackson.databind.util.SimpleLookupCache
import java.util.Properties
import java.util.concurrent.atomic.AtomicReference

/**
 * How [StateJson.shape] describes domain subclasses of containers and references, regardless of whether they declare
 * type parameters of their own (#11050), while leaving platform containers unchanged.
 */
class StateShapeContainerSubclassTest {
    data class Line(val x: Int, val note: String? = null)

    abstract class WithoutNote {
        @get:JsonIgnore
        abstract val note: String?
    }

    enum class Key { A, B }

    class Lines : ArrayList<Line>()
    class LineMap : LinkedHashMap<String, Line>()
    class EnumKeyMap : LinkedHashMap<Key, Line>()
    class StringMap<V> : LinkedHashMap<String, V>()
    class ToLines<K> : LinkedHashMap<K, Line>()
    class TaggedLines<T> : ArrayList<Line>()
    class Grouped<V> : LinkedHashMap<String, List<V>>()

    class HoldsContainers(
        val lines: Lines,
        val map: LineMap,
        val byKey: EnumKeyMap,
        val stringMap: StringMap<Line>,
        val toLines: ToLines<Key>,
        val tagged: TaggedLines<String>,
        val grouped: Grouped<Payment>,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Payment {
        @JsonTypeName("card")
        data class Card(val number: String) : Payment

        @JsonTypeName("cash")
        data class Cash(val amount: Int) : Payment
    }

    interface Bare
    data class Small(val a: Int) : Bare
    data class Large(val b: Int) : Bare

    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "k")
    @JsonSubTypes(JsonSubTypes.Type(Small::class, name = "small"), JsonSubTypes.Type(Large::class, name = "large"))
    annotation class Sized

    class Bares : ArrayList<Bare>()
    class Payments : ArrayList<Payment>()

    class HoldsSizedBares(@field:Sized val held: Bares)
    class HoldsSerializedContent(@get:JsonSerialize(contentUsing = ToStringSerializer::class) val held: Payments)
    class HoldsSerializedWhole(@get:JsonSerialize(using = ToStringSerializer::class) val held: Lines)

    class DelegatedLines(private val all: List<Line> = emptyList()) : List<Line> by all

    @JvmInline
    value class BoxedLines(val lines: DelegatedLines)

    class HoldsBoxedLines(val held: BoxedLines)
    class HoldsBoxedLinesList(val held: List<BoxedLines>)

    class SelfList : ArrayList<SelfList>()
    class HoldsWholeSelfList(@get:JsonSerialize(using = ToStringSerializer::class) val held: SelfList)
    class HoldsSelfListKey(val held: Map<SelfList, Int>)

    class AlphaList : ArrayList<BetaList>()
    class BetaList : ArrayList<AlphaList>()

    class JObj : LinkedHashMap<String, JArr>()
    class JArr : ArrayList<JObj>()

    class RefX : AtomicReference<List<RefY>>()
    class RefY : AtomicReference<List<RefX>>()
    class HoldsMutualRefs(val x: RefX, val y: RefY, val list: List<RefX>)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface PolyContainer {
        @JsonTypeName("self")
        class SelfPoly : ArrayList<SelfPoly>(), PolyContainer

        @JsonTypeName("ref")
        class LinePolyRef : AtomicReference<Line>(), PolyContainer

        @JsonTypeName("payref")
        class PaymentPolyRef : AtomicReference<Payment>(), PolyContainer

        @JsonTypeName("selfref")
        class SelfPolyRef : AtomicReference<SelfPolyRef>(), PolyContainer
    }

    class LineRef : AtomicReference<Line>()
    class PaymentRef : AtomicReference<Payment>()
    class LinesRef : AtomicReference<List<Line>>()
    class SelfRef : AtomicReference<SelfRef>()
    class HoldsSelfRefKey(val held: Map<SelfRef, Int>)
    class HoldsSerializedRef(@get:JsonSerialize(using = ToStringSerializer::class) val held: LineRef)
    class HoldsSerializedRefContent(
        @get:JsonSerialize(contentUsing = ToStringSerializer::class)
        val held: List<LineRef>,
    )
    class HoldsRefKey(val held: Map<LineRef, Int>)
    class HoldsPaymentRefKey(val held: Map<PaymentRef, Int>)
    class HoldsGenericArrays(val lines: Array<List<Line>>, val summaries: Array<List<Summary>>)

    class CustomRef : AtomicReference<Payment>() {
        @JsonValue
        fun text(): String = get().toString()
    }

    @JsonSerialize(using = ToStringSerializer::class)
    class SerializedRef : AtomicReference<Payment>()

    class TextLines : ArrayList<Line>() {
        @JsonValue
        fun text(): String = size.toString()
    }

    data class Summary(val count: Int)

    class BeanLines : ArrayList<Line>() {
        @JsonValue
        fun summary(): Summary = Summary(size)
    }

    @JsonSerialize(using = ToStringSerializer::class)
    class CustomLines : ArrayList<Line>()

    @JsonFormat(shape = JsonFormat.Shape.POJO)
    class PojoLines(val label: String = "") : ArrayList<Line>()

    class HoldsPlatformContainers(
        val rawList: List<*>,
        val properties: Properties,
    )

    @Test
    fun `domain container subclasses describe their key and element types regardless of type parameters`() {
        val line = "{note:java.lang.String,x:int}"
        val payment = "oneOf(PROPERTY type;card:{number:java.lang.String},cash:{amount:int})"
        val sized = "oneOf(PROPERTY k;large:{b:int},small:{a:int})"
        shapes(
            Lines::class.java to "${Lines::class.java.name}<$line>",
            LineMap::class.java to "${LineMap::class.java.name}<java.lang.String,$line>",
            EnumKeyMap::class.java to "${EnumKeyMap::class.java.name}<enum(A,B),$line>",
            HoldsContainers::class.java to "{" +
                "byKey:${EnumKeyMap::class.java.name}<enum(A,B),$line>," +
                "grouped:${Grouped::class.java.name}<java.lang.String,java.util.List<$payment>>," +
                "lines:${Lines::class.java.name}<$line>," +
                "map:${LineMap::class.java.name}<java.lang.String,$line>," +
                "stringMap:${StringMap::class.java.name}<java.lang.String,$line>," +
                "tagged:${TaggedLines::class.java.name}<$line>," +
                "toLines:${ToLines::class.java.name}<enum(A,B),$line>" +
                "}",
            HoldsSizedBares::class.java to "{held:${Bares::class.java.name}<$sized>}",
            HoldsSerializedContent::class.java to "{held:${Payments::class.java.name}<{}>}",
            HoldsSerializedWhole::class.java to "{held:${Lines::class.java.name}<$line>}",
            HoldsBoxedLines::class.java to "{held:${DelegatedLines::class.java.name}<$line>}",
            HoldsBoxedLinesList::class.java to "{held:java.util.List<${DelegatedLines::class.java.name}<$line>>}",
        )
        // Adding a field to the element class changes the fingerprint of the container subclass.
        val withoutNote = StateJson.mapper.rebuild().addMixIn(Line::class.java, WithoutNote::class.java).build()
        StateJson.fingerprint(Lines::class.java, withoutNote).assert()
            .isNotEqualTo(StateJson.fingerprint(Lines::class.java))
        // Property-level type info actually writes the type id on a parameterless list subclass.
        val bares = Bares().apply { add(Small(1)) }
        StateJson.mapper.writeValueAsString(HoldsSizedBares(bares)).assert()
            .isEqualTo("""{"held":[{"k":"small","a":1}]}""")
    }

    @Test
    fun `self-containing and mutually recursive container subclasses terminate with deterministic shapes`() {
        // Resolve BetaList before AlphaList on a fresh mapper, and AlphaList before BetaList on another.
        val betaFirst = StateJson.mapper.rebuild().build()
        val betaShape = StateJson.shape(BetaList::class.java, betaFirst)
        val alphaAfterBeta = StateJson.shape(AlphaList::class.java, betaFirst)

        val alphaFirst = StateJson.mapper.rebuild().build()
        val alphaShape = StateJson.shape(AlphaList::class.java, alphaFirst)
        val betaAfterAlpha = StateJson.shape(BetaList::class.java, alphaFirst)

        alphaShape.assert().isEqualTo("${AlphaList::class.java.name}<${BetaList::class.java.name}<^2>>")
        alphaAfterBeta.assert().isEqualTo(alphaShape)
        betaShape.assert().isEqualTo("${BetaList::class.java.name}<${AlphaList::class.java.name}<^2>>")
        betaAfterAlpha.assert().isEqualTo(betaShape)

        // Partial TypeFactory cache eviction must never alter mutually recursive container fingerprints.
        val expectedJObj = "${JObj::class.java.name}<java.lang.String,${JArr::class.java.name}<^2>>"
        val freshMapper = StateJson.mapper.rebuild().build()
        val freshShape = StateJson.shape(JObj::class.java, freshMapper)
        val freshFp = StateJson.fingerprint(JObj::class.java, freshMapper)
        freshShape.assert().isEqualTo(expectedJObj)

        val tinyCacheMapper = StateJson.mapper.rebuild()
            .typeFactory(TypeFactory.createDefaultInstance().withCache(SimpleLookupCache(0, 1)))
            .build()
        StateJson.shape(JArr::class.java, tinyCacheMapper)
        StateJson.shape(JObj::class.java, tinyCacheMapper).assert().isEqualTo(expectedJObj)
        StateJson.fingerprint(JObj::class.java, tinyCacheMapper).assert().isEqualTo(freshFp)

        val partialEvictMapper = StateJson.mapper.rebuild()
            .typeFactory(TypeFactory.createDefaultInstance().withCache(SimpleLookupCache(0, 2)))
            .build()
        // Populate JArr + JObj, evict JObj while keeping JArr cached, then describe JObj again.
        partialEvictMapper.constructType(JArr::class.java)
        partialEvictMapper.constructType(Line::class.java)
        partialEvictMapper.constructType(JArr::class.java)
        StateJson.shape(JObj::class.java, partialEvictMapper).assert().isEqualTo(expectedJObj)
        StateJson.fingerprint(JObj::class.java, partialEvictMapper).assert().isEqualTo(freshFp)

        // Mutually recursive non-generic reference subclasses must stay deterministic across resolution orders and
        // cache evictions.
        val expectedRefX = "java.util.List<java.util.List<^2>>"
        val expectedMutual = "{list:$expectedRefX,x:$expectedRefX,y:$expectedRefX}"
        val refXFirst = StateJson.mapper.rebuild().build()
        StateJson.shape(RefX::class.java, refXFirst).assert().isEqualTo(expectedRefX)
        StateJson.shape(HoldsMutualRefs::class.java, refXFirst).assert().isEqualTo(expectedMutual)

        val refYFirst = StateJson.mapper.rebuild().build()
        StateJson.shape(RefY::class.java, refYFirst).assert().isEqualTo(expectedRefX)
        StateJson.shape(HoldsMutualRefs::class.java, refYFirst).assert().isEqualTo(expectedMutual)

        StateJson.shape(RefY::class.java, tinyCacheMapper).assert().isEqualTo(expectedRefX)
        StateJson.shape(RefX::class.java, tinyCacheMapper).assert().isEqualTo(expectedRefX)
        StateJson.shape(HoldsMutualRefs::class.java, tinyCacheMapper).assert().isEqualTo(expectedMutual)

        val line = "{note:java.lang.String,x:int}"
        val payment = "oneOf(PROPERTY type;card:{number:java.lang.String},cash:{amount:int})"
        shapes(
            SelfList::class.java to "${SelfList::class.java.name}<^1>",
            HoldsWholeSelfList::class.java to "{held:${SelfList::class.java.name}<^1>}",
            HoldsSelfListKey::class.java to "{held:java.util.Map<${SelfList::class.java.name}<^1>,java.lang.Integer>}",
            PolyContainer::class.java to "oneOf(PROPERTY kind;" +
                "payref:$payment," +
                "ref:$line," +
                "self:${PolyContainer.SelfPoly::class.java.name}<oneOf(PROPERTY kind;self:^2)>," +
                "selfref:${PolyContainer.SelfPolyRef::class.java.name})",
        )
    }

    @Test
    fun `domain reference subclasses unwrap to what they refer to and self-references terminate`() {
        val line = "{note:java.lang.String,x:int}"
        val payment = "oneOf(PROPERTY type;card:{number:java.lang.String},cash:{amount:int})"
        // Jackson's ReferenceTypeSerializer takes precedence over @JsonValue on AtomicReference subclasses,
        // while a class-level @JsonSerialize(using = ...) overrides it.
        val customRef = CustomRef().apply { set(Payment.Card("1")) }
        val serializedRef = SerializedRef().apply { set(Payment.Card("1")) }
        StateJson.mapper.writeValueAsString(customRef).assert().isEqualTo("""{"type":"card","number":"1"}""")
        StateJson.mapper.writeValueAsString(serializedRef).assert().isEqualTo(""""Card(number=1)"""")
        shapes(
            LineRef::class.java to line,
            PaymentRef::class.java to payment,
            LinesRef::class.java to "java.util.List<$line>",
            SelfRef::class.java to SelfRef::class.java.name,
            HoldsSelfRefKey::class.java to "{held:java.util.Map<${SelfRef::class.java.name},java.lang.Integer>}",
            HoldsSerializedRef::class.java to "{held:$line}",
            HoldsSerializedRefContent::class.java to "{held:java.util.List<$line>}",
            HoldsRefKey::class.java to "{held:java.util.Map<$line,java.lang.Integer>}",
            HoldsPaymentRefKey::class.java to "{held:java.util.Map<{},java.lang.Integer>}",
            HoldsGenericArrays::class.java to
                "{lines:java.util.List<$line>[],summaries:java.util.List<{count:int}>[]}",
            CustomRef::class.java to payment,
            SerializedRef::class.java to SerializedRef::class.java.name,
        )
        val withoutNote = StateJson.mapper.rebuild().addMixIn(Line::class.java, WithoutNote::class.java).build()
        StateJson.fingerprint(HoldsSerializedRef::class.java, withoutNote).assert()
            .isNotEqualTo(StateJson.fingerprint(HoldsSerializedRef::class.java))
    }

    @Test
    fun `containers written as scalars or POJOs match Jackson, and platform types keep theirs`() {
        StateJson.mapper.writeValueAsString(TextLines().apply { add(Line(1)) }).assert().isEqualTo(""""1"""")
        StateJson.mapper.writeValueAsString(BeanLines().apply { add(Line(1)) }).assert().isEqualTo("""{"count":1}""")
        shapes(
            TextLines::class.java to TextLines::class.java.name,
            BeanLines::class.java to "{count:int}",
            CustomLines::class.java to CustomLines::class.java.name,
            List::class.java to "java.util.List",
            Map::class.java to "java.util.Map",
            Properties::class.java to "java.util.Properties",
            HoldsPlatformContainers::class.java to
                "{properties:java.util.Properties,rawList:java.util.List<java.lang.Object>}",
        )
        StateJson.shape(PojoLines::class.java).assert().startsWith("{").contains("label:java.lang.String").endsWith("}")
    }

    private fun shapes(vararg expected: Pair<Class<*>, String>) =
        expected.forEach { (type, shape) -> StateJson.shape(type).assert().isEqualTo(shape) }
}
