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

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonRawValue
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenNode
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads.Writer
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import tools.jackson.core.JacksonException
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer
import tools.jackson.databind.util.StdConverter
import java.util.Optional

/**
 * Fixtures and fidelity assertions for the nine #8096 model gaps plus `IndexedListSerializer` and `RawSerializer`,
 * each checked against what `StateJson.mapper` actually writes and reads back.
 */
class WrittenModelFidelityTest {
    class FuBad {
        @get:JsonProperty("a")
        val x: Int = 1

        @get:JsonProperty("a")
        val y: Int = 2
    }

    class FuOwnsBad(val bad: FuBad)

    sealed interface FuShape {
        class Circle(val r: Int) : FuShape

        class Square(val s: Int) : FuShape
    }

    class FuHoldsShape(@field:JsonDeserialize(`as` = FuShape.Circle::class) val shape: FuShape)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
    @JsonSubTypes(JsonSubTypes.Type(FuTypedA::class, name = "a"))
    interface FuTyped {
        val common: String
    }

    class FuTypedA(override val common: String, val extra: String) : FuTyped

    class FuHoldsTyped(@get:JsonSerialize(typing = JsonSerialize.Typing.STATIC) val typed: FuTyped)

    class FuHoldsTypedList(@get:JsonSerialize(typing = JsonSerialize.Typing.STATIC) val typed: List<FuTyped>)

    sealed interface FuLeaves {
        val common: String

        class One(override val common: String, val extra: String) : FuLeaves
    }

    class FuHoldsLeaves(@get:JsonSerialize(typing = JsonSerialize.Typing.STATIC) val leaves: FuLeaves)

    interface FuPlainHeld {
        val holder: String
    }

    class FuPlainCard(override val holder: String, val number: String) : FuPlainHeld

    class FuHoldsStaticAs(
        @get:JsonSerialize(typing = JsonSerialize.Typing.STATIC)
        @field:JsonDeserialize(`as` = FuPlainCard::class)
        val held: FuPlainHeld,
    )

    class FuValue(val a: String, val b: String) {
        override fun toString(): String = "$a/$b"
    }

    class FuValueConverter : StdConverter<FuValue, String>() {
        override fun convert(value: FuValue): String = value.toString()
    }

    class FuAnyConverter : StdConverter<FuValue, Any>() {
        override fun convert(value: FuValue): Any = value.toString()
    }

    class FuHoldsRef(@get:JsonSerialize(contentUsing = ToStringSerializer::class) val ref: Optional<FuValue>)

    class FuHoldsRefConverter(@get:JsonSerialize(contentConverter = FuValueConverter::class) val ref: Optional<FuValue>)

    class FuHoldsRefAnyConverter(
        @get:JsonSerialize(contentConverter = FuAnyConverter::class) val ref: Optional<FuValue>,
    )

    class FuPlainMaybe(val held: Optional<WoHeld>)

    @JsonSerialize(typing = JsonSerialize.Typing.STATIC)
    class FuStaticClassFinalMaybe(val held: Optional<String>)

    @JsonSerialize(typing = JsonSerialize.Typing.STATIC)
    class FuStaticClassAnyMaybe(val held: Optional<Any>)

    class FuUnwrappedOwner(@JsonUnwrapped val held: WoHeld)

    class FuPrefixedUnwrappedOwner(@JsonUnwrapped(prefix = "p_") val held: WoHeld)

    sealed interface FuRecursiveUnwrapBase {
        class Leaf(
            val code: String,
            @JsonUnwrapped(prefix = "p_") val next: FuRecursiveUnwrapBase? = null,
        ) : FuRecursiveUnwrapBase
    }

    class FuRecursiveUnwrapOwner(@JsonUnwrapped(prefix = "p_") val held: FuRecursiveUnwrapBase)

    sealed interface FuCycleUnwrapBase {
        class Leaf(
            val code: String,
            @JsonUnwrapped(prefix = "q_") val next: FuCycleUnwrapBase? = null,
        ) : FuCycleUnwrapBase
    }

    class FuCycleUnwrapOwner(@JsonUnwrapped(prefix = "p_") val held: FuCycleUnwrapBase.Leaf)

    class FuConflictingSetters(val a: String) {
        private var bValue: String = ""

        @JsonSetter("b")
        fun setFirst(value: String) {
            bValue = value
        }

        @JsonSetter("b")
        fun setSecond(value: String) {
            bValue = value
        }
    }

    class FuHoldsArrayList(val items: ArrayList<FuValue>)

    class FuHoldsRaw(@get:JsonRawValue val raw: FuValue)

    private fun propertyOf(model: WrittenModel, name: String): WrittenNode.Property =
        model.objectOf(model.root)!!.property(name)!!

    @Test
    fun `item 1 - serializer resolution exception clears writer cache so repeated walks stay Unknown`() {
        assertThrownBy<JacksonException> {
            StateJson.mapper.rebuild().build().writeValueAsString(FuOwnsBad(FuBad()))
        }

        val mapper = StateJson.mapper.rebuild().build()
        val first = WrittenModel.of(FuOwnsBad::class.java, mapper)
        val second = WrittenModel.of(FuOwnsBad::class.java, mapper)

        (first.root as WrittenNode.Unknown).reason.assert().contains("no serializer")
        (second.root as WrittenNode.Unknown).reason.assert().contains("no serializer")
    }

    @Test
    fun `item 2 - named subtypes beside a property JsonDeserialize as preserve subtypes and read target`() {
        StateJson.mapper.writeValueAsString(FuHoldsShape(FuShape.Square(1))).assert()
            .isEqualTo("""{"shape":{"s":1}}""")
        StateJson.mapper.readValue("""{"shape":{"r":1}}""", FuHoldsShape::class.java).shape.assert()
            .isInstanceOf(FuShape.Circle::class.java)

        val union = propertyOf(WrittenModel.of(FuHoldsShape::class.java), "shape").node as WrittenNode.Union
        union.typeId.assert().isNull()
        union.readAs.assert().isFalse()
        union.readType.assert().isEqualTo(FuShape.Circle::class.java)
        union.branches.map { it.node.type.rawClass }.assert()
            .containsExactlyInAnyOrder(FuShape.Circle::class.java, FuShape.Square::class.java)
    }

    @Test
    fun `item 3 - type id union under static typing writes declared getters and shows subtype extra unwritten`() {
        StateJson.mapper.writeValueAsString(FuHoldsTyped(FuTypedA("c", "e"))).assert()
            .isEqualTo("""{"typed":{"@type":"a","common":"c"}}""")
        assertThrownBy<JacksonException> {
            StateJson.mapper.readValue("""{"typed":{"@type":"a","common":"c"}}""", FuHoldsTyped::class.java)
        }

        val model = WrittenModel.of(FuHoldsTyped::class.java)
        val union = propertyOf(model, "typed").node as WrittenNode.Union
        union.typeId!!.property.assert().isEqualTo("@type")
        val branch = union.branches.single()
        branch.name.assert().isEqualTo("a")
        val obj = model.objectOf(branch.node)!!
        obj.property("common")!!.let { it.written to it.read }.assert().isEqualTo(true to WrittenNode.Read.CREATOR)
        obj.property("extra")!!.let { it.written to it.read }.assert().isEqualTo(false to WrittenNode.Read.CREATOR)

        val listModel = WrittenModel.of(FuHoldsTypedList::class.java)
        val elemUnion = (propertyOf(listModel, "typed").node as WrittenNode.Array).element as WrittenNode.Union
        val elemObj = listModel.objectOf(elemUnion.branches.single().node)!!
        elemObj.property("extra")!!.let { it.written to it.read }.assert().isEqualTo(false to WrittenNode.Read.CREATOR)
    }

    @Test
    fun `item 4 - named subtypes under static typing become the declared interface object`() {
        StateJson.mapper.writeValueAsString(FuHoldsLeaves(FuLeaves.One("c", "e"))).assert()
            .isEqualTo("""{"leaves":{"common":"c"}}""")
        assertThrownBy<JacksonException> {
            StateJson.mapper.readValue("""{"leaves":{"common":"c"}}""", FuHoldsLeaves::class.java)
        }

        val model = WrittenModel.of(FuHoldsLeaves::class.java)
        val obj = model.objectOf(propertyOf(model, "leaves").node)!!
        obj.type.rawClass.assert().isEqualTo(FuLeaves::class.java)
        obj.readsProperties.assert().isFalse()
        obj.property("common")!!.let { it.written to it.read }.assert().isEqualTo(true to null)
        obj.property("extra").assert().isNull()
    }

    @Test
    fun `item 5 - static typing beside property JsonDeserialize as reports read-only subtype property`() {
        StateJson.mapper.writeValueAsString(FuHoldsStaticAs(FuPlainCard("h", "n"))).assert()
            .isEqualTo("""{"held":{"holder":"h"}}""")
        assertThrownBy<JacksonException> {
            StateJson.mapper.readValue("""{"held":{"holder":"h"}}""", FuHoldsStaticAs::class.java)
        }

        val model = WrittenModel.of(FuHoldsStaticAs::class.java)
        val obj = model.objectOf(propertyOf(model, "held").node)!!
        obj.type.rawClass.assert().isEqualTo(FuPlainHeld::class.java)
        obj.readsProperties.assert().isTrue()
        obj.property("holder")!!.let { it.written to it.read }.assert().isEqualTo(true to WrittenNode.Read.CREATOR)
        val number = obj.property("number")!!
        number.let { it.written to it.read }.assert().isEqualTo(false to WrittenNode.Read.CREATOR)
        number.reading.assert().isEqualTo(FuPlainCard::class.java)
    }

    @Test
    fun `item 6 - reference contentUsing and contentConverter apply to reference content and do not falsely grow`() {
        StateJson.mapper.writeValueAsString(FuHoldsRef(Optional.of(FuValue("x", "y")))).assert()
            .isEqualTo("""{"ref":"x/y"}""")

        val refNode = propertyOf(WrittenModel.of(FuHoldsRef::class.java), "ref").node as WrittenNode.Reference
        (refNode.content as WrittenNode.Scalar).serializer.assert().isEqualTo(ToStringSerializer::class.java.name)

        val convNode = propertyOf(WrittenModel.of(FuHoldsRefConverter::class.java), "ref").node
            as WrittenNode.Reference
        (convNode.content as WrittenNode.Declared).why.assert().contains("FuValueConverter")

        val anyConvNode = propertyOf(WrittenModel.of(FuHoldsRefAnyConverter::class.java), "ref").node
            as WrittenNode.Reference
        (anyConvNode.content as WrittenNode.Declared).why.assert().contains("FuAnyConverter")

        // GtRefWhole and GtReadRefWhole write/read their reference content whole: neither grows.
        val whole = WrittenModel.of(GtRefWhole::class.java)
        whole.objectOf(whole.root).assert().isNotNull()
        val readWhole = WrittenModel.of(GtReadRefWhole::class.java)
        readWhole.objectOf(readWhole.root).assert().isNotNull()
    }

    @Test
    fun `item 7 - order-dependent reference static typing answers Unknown in both walk orders`() {
        val firstStatic = StateJson.mapper.rebuild().build()
        val staticFirst = propertyOf(WrittenModel.of(WoStaticClassMaybe::class.java, firstStatic), "held").node
        (staticFirst as WrittenNode.Unknown).reason.assert().contains("serialization order")
        val plainAfterStatic = propertyOf(WrittenModel.of(FuPlainMaybe::class.java, firstStatic), "held").node
        (plainAfterStatic as WrittenNode.Unknown).reason.assert().contains("serialization order")

        val firstPlain = StateJson.mapper.rebuild().build()
        val plainFirst = propertyOf(WrittenModel.of(FuPlainMaybe::class.java, firstPlain), "held").node
            as WrittenNode.Reference
        (plainFirst.content as WrittenNode.Union).readAs.assert().isTrue()
        val staticAfterPlain = propertyOf(WrittenModel.of(WoStaticClassMaybe::class.java, firstPlain), "held").node
        (staticAfterPlain as WrittenNode.Unknown).reason.assert().contains("serialization order")

        // A final or Object reference content type on a static-typed class is not order-dependent, nor is USE_STATIC_TYPING.
        val finalRef = propertyOf(WrittenModel.of(FuStaticClassFinalMaybe::class.java), "held").node
            as WrittenNode.Reference
        finalRef.content.assert().isInstanceOf(WrittenNode.Scalar::class.java)
        val anyRef = propertyOf(WrittenModel.of(FuStaticClassAnyMaybe::class.java), "held").node
            as WrittenNode.Reference
        anyRef.content.assert().isInstanceOf(WrittenNode.Unknown::class.java)
        val staticMapper = StateJson.mapper.rebuild().enable(MapperFeature.USE_STATIC_TYPING).build()
        val staticRef = propertyOf(WrittenModel.of(FuPlainMaybe::class.java, staticMapper), "held").node
            as WrittenNode.Reference
        staticRef.content.assert().isInstanceOf(WrittenNode.Bean::class.java)
    }

    @Test
    fun `item 8 - unwrapped abstract value stays an open readAs union and causes no false UnwrittenReads refusal`() {
        val json = StateJson.mapper.writeValueAsString(FuUnwrappedOwner(WoCard("h", "n")))
        json.assert().isEqualTo("""{"holder":"h","number":"n"}""")
        val readBack = StateJson.mapper.readValue(json, FuUnwrappedOwner::class.java)
        (readBack.held as WoCard).let { it.holder to it.number }.assert().isEqualTo("h" to "n")

        val model = WrittenModel.of(FuUnwrappedOwner::class.java)
        val union = propertyOf(model, "held").node as WrittenNode.Union
        union.readAs.assert().isTrue()
        val card = model.objectOf(union.branches.single().node)!!
        card.type.rawClass.assert().isEqualTo(WoCard::class.java)
        card.property("holder")!!.let { it.written to it.read }.assert().isEqualTo(true to WrittenNode.Read.CREATOR)
        card.property("number")!!.let { it.written to it.read }.assert().isEqualTo(true to WrittenNode.Read.CREATOR)

        UnwrittenReads.problems(
            "x",
            FuUnwrappedOwner::class.java,
            Writer.WOW_JSON,
            WrittenModels(),
        ).assert().isEmpty()

        // Prefixed unwrapped abstract property prefixes branch property names, and recursive unwrapped hierarchies terminate.
        val prefixed = WrittenModel.of(FuPrefixedUnwrappedOwner::class.java)
        val prefixedUnion = propertyOf(prefixed, "held").node as WrittenNode.Union
        val prefixedCard = prefixed.objectOf(prefixedUnion.branches.single().node)!!
        prefixedCard.property("p_holder")!!.written.assert().isTrue()
        prefixedCard.property("p_number")!!.written.assert().isTrue()

        val recursive = WrittenModel.of(FuRecursiveUnwrapOwner::class.java)
        val recursiveUnion = propertyOf(recursive, "held").node as WrittenNode.Union
        val leafObj = recursive.objectOf(recursiveUnion.branches.single().node)!!
        (leafObj.property("p_next")!!.node as WrittenNode.Unknown).reason.assert()
            .contains("unwraps a value of its own")

        val cycle = WrittenModel.of(FuCycleUnwrapOwner::class.java)
        val cycleLeaf = cycle.objectOf(propertyOf(cycle, "held").node)!!
        val cycleUnion = cycleLeaf.property("p_next")!!.node as WrittenNode.Union
        (cycleUnion.branches.single().node as WrittenNode.Unknown).reason.assert()
            .contains("unwraps a value of its own")
    }

    @Test
    fun `item 9 and serializer rows - conflicting reader stays non-reading object and ArrayList or JsonRawValue are classed`() {
        val conflicting = WrittenModel.of(FuConflictingSetters::class.java)
        val obj = conflicting.objectOf(conflicting.root)!!
        obj.readsProperties.assert().isFalse()
        obj.property("a")!!.written.assert().isTrue()

        val listModel = WrittenModel.of(FuHoldsArrayList::class.java)
        val array = propertyOf(listModel, "items").node as WrittenNode.Array
        listModel.objectOf(array.element)!!.type.rawClass.assert().isEqualTo(FuValue::class.java)

        val rawModel = WrittenModel.of(FuHoldsRaw::class.java)
        (propertyOf(rawModel, "raw").node as WrittenNode.Declared).why.assert().contains("RawSerializer")
    }
}
