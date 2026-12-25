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
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.DatabindContext
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.annotation.JsonTypeIdResolver
import tools.jackson.databind.exc.InvalidTypeIdException
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsontype.impl.TypeIdResolverBase
import tools.jackson.databind.ser.std.ToStringSerializer
import java.util.EnumSet
import java.util.Optional

/**
 * How [StateJson.shape] describes concrete classes and value classes that carry a `@JsonTypeInfo` discriminator of
 * their own or from a supertype (#11249): renaming the type id or its property invalidates existing snapshots, so the
 * fingerprint records where the id is written and which id is resolved.
 */
class StateShapeConcreteSubtypeTest {
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Payment {
        @JsonTypeName("card")
        data class Card(val number: String) : Payment

        @JsonTypeName("level")
        enum class Level : Payment { LOW, HIGH }

        @JsonTypeName("tag")
        class Tag(@get:JsonValue val text: String) : Payment

        @JsonTypeName("lines")
        class Lines : ArrayList<String>(), Payment

        @JsonTypeName("cards")
        class CardLines : ArrayList<Card>(), Payment
    }

    @JsonTypeName("card_v2")
    private abstract class CardV2

    @JsonTypeName("level_v2")
    private abstract class LevelV2

    @JsonTypeName("tag_v2")
    private abstract class TagV2

    @JsonTypeName("lines_v2")
    private abstract class LinesV2

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind2")
    private abstract class PaymentKind2

    data class Page<T>(val item: T)
    data class HoldsCard(val held: Payment.Card)
    data class HoldsCardList(val held: List<Payment.Card>)
    data class HoldsCardMap(val held: Map<String, Payment.Card>)
    data class HoldsCardOptional(val held: Optional<Payment.Card>)
    class HoldsCardArray(val held: Array<Payment.Card>)
    data class HoldsCardPage(val held: Page<Payment.Card>)
    data class HoldsLevel(val held: Payment.Level)
    class HoldsTag(val held: Payment.Tag)
    data class HoldsLines(val held: Payment.Lines)
    data class HoldsLinesList(val held: List<Payment.Lines>)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Chain {
        @JsonTypeName("node")
        data class SelfSub(val next: SelfSub?) : Chain
    }

    @JsonTypeName("node_v2")
    private abstract class SelfSubV2

    data class HoldsSelfSubList(val held: List<Chain.SelfSub>)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    open class OpenBase(val amount: Int)

    @JsonTypeName("open_v2")
    private abstract class OpenBaseV2

    data class Item(val sku: String)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Medium

    @JvmInline
    @JsonTypeName("item")
    value class ItemMedium(val item: Item) : Medium

    @JvmInline
    @JsonTypeName("items")
    value class ItemsMedium(val items: List<Item>) : Medium, List<Item> by items

    /** Boxed even as a nullable property because its held value is itself nullable. */
    @JvmInline
    @JsonTypeName("maybe_item")
    value class MaybeItemMedium(val item: Item?) : Medium

    @JsonTypeName("item_v2")
    private abstract class ItemMediumV2

    @JsonTypeName("items_v2")
    private abstract class ItemsMediumV2

    @JsonTypeName("maybe_item_v2")
    private abstract class MaybeItemMediumV2

    class HoldsItemMediumList(val held: List<ItemMedium>) : ValueClassesTest.Holder()
    class HoldsItemMediumMap(val held: Map<String, ItemMedium>) : ValueClassesTest.Holder()
    class HoldsItemMediumOptional(val held: Optional<ItemMedium>) : ValueClassesTest.Holder()
    class HoldsNullableMaybeItemMedium(val held: MaybeItemMedium?) : ValueClassesTest.Holder()
    class HoldsItemsMediumList(val held: List<ItemsMedium>) : ValueClassesTest.Holder()

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface InnerPoly {
        @JsonTypeName("one")
        data class One(val x: Int) : InnerPoly

        @JsonTypeName("two")
        data class Two(val y: Int) : InnerPoly
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Outcome<out T>

    @JvmInline
    @JsonTypeName("ok")
    value class Ok<T>(val value: T) : Outcome<T>

    @JsonTypeName("ok_v2")
    private abstract class OkV2

    class HoldsOkList(val held: List<Ok<List<InnerPoly>>>) : ValueClassesTest.Holder()
    class HoldsOkInnerPoly(val held: List<Ok<InnerPoly>>) : ValueClassesTest.Holder()

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Solo {
        @JsonTypeName("only")
        data class Only(val x: Int) : Solo
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(ListedAsOther::class, name = "listed"))
    interface Aliased

    @JsonTypeName("own")
    data class ListedAsOther(val x: Int) : Aliased

    data class HoldsTwoCards(val a: Payment.Card, val b: Payment.Card, val c: List<Payment.Card>)

    data class PropOverrides(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
        val classed: Payment.Card,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXTERNAL_PROPERTY, property = "ext")
        val external: Payment.Card,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
        val plain: Payment.Card,
    )

    class PlainLines(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
        val direct: Payment.Lines,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
        val listed: List<Payment.Lines>,
    )

    class ContentSerializedLines(
        val plain: Payment.CardLines,
        @get:JsonSerialize(contentUsing = ToStringSerializer::class)
        val serialized: Payment.CardLines,
    )

    class ValueIds : TypeIdResolverBase() {
        override fun idFromValue(ctxt: DatabindContext, value: Any): String = value.javaClass.simpleName
        override fun idFromValueAndType(ctxt: DatabindContext, value: Any?, type: Class<*>): String =
            idFromValue(ctxt, requireNotNull(value))

        override fun getMechanism(): JsonTypeInfo.Id = JsonTypeInfo.Id.CUSTOM
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.CUSTOM, property = "kind")
    @JsonTypeIdResolver(ValueIds::class)
    sealed interface CustomPoly {
        data class One(val x: Int) : CustomPoly
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.DEDUCTION)
    sealed interface DeducedPoly {
        data class One(val x: Int) : DeducedPoly
    }

    data class CardKey(val held: Map<Payment.Card, Int>)
    data class HoldsEnumSet(val held: EnumSet<Payment.Level>)
    data class SubTypesOnlyLines(
        @field:JsonSubTypes(JsonSubTypes.Type(Payment.Lines::class, name = "ignored"))
        val held: List<Payment.Lines>,
    )

    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "k")
    @JsonSubTypes(JsonSubTypes.Type(PlainItem::class, name = "item"))
    annotation class Tagged

    data class PlainItem(val x: Int)
    data class OnPair(@field:Tagged val held: Pair<PlainItem, Int>)

    @Test
    fun `renaming the type id of a concrete class subtype invalidates snapshots and changes the fingerprint`() {
        val v2Card = renamed(Payment.Card::class.java, CardV2::class.java)
        val card = Payment.Card("4111")
        assertRenamedFailsAndDiffers(card, Payment.Card::class.java, v2Card)
        assertRenamedFailsAndDiffers(HoldsCard(card), HoldsCard::class.java, v2Card)
        assertRenamedFailsAndDiffers(HoldsCardList(listOf(card)), HoldsCardList::class.java, v2Card)
        assertRenamedFailsAndDiffers(HoldsCardMap(mapOf("a" to card)), HoldsCardMap::class.java, v2Card)
        assertRenamedFailsAndDiffers(HoldsCardOptional(Optional.of(card)), HoldsCardOptional::class.java, v2Card)
        assertRenamedFailsAndDiffers(HoldsCardPage(Page(card)), HoldsCardPage::class.java, v2Card)
        assertRenamedFailsAndDiffers(
            HoldsSelfSubList(listOf(Chain.SelfSub(Chain.SelfSub(null)))),
            HoldsSelfSubList::class.java,
            renamed(Chain.SelfSub::class.java, SelfSubV2::class.java),
        )
        StateJson.fingerprint(HoldsCardArray::class.java, v2Card).assert()
            .isNotEqualTo(StateJson.fingerprint(HoldsCardArray::class.java))
        val kind2 = renamed(Payment::class.java, PaymentKind2::class.java)
        assertRenamedFailsAndDiffers(HoldsCard(card), HoldsCard::class.java, kind2)
    }

    @Test
    fun `enum, JsonValue, open unlisted and container concrete subtypes record their type id`() {
        val v2Level = renamed(Payment.Level::class.java, LevelV2::class.java)
        assertRenamedFailsAndDiffers(HoldsLevel(Payment.Level.LOW), HoldsLevel::class.java, v2Level)

        val v2Tag = renamed(Payment.Tag::class.java, TagV2::class.java)
        val tagJson = StateJson.mapper.writeValueAsString(HoldsTag(Payment.Tag("t")))
        tagJson.assert().isEqualTo("""{"held":["tag","t"]}""")
        assertThrows<InvalidTypeIdException> { v2Tag.readValue(tagJson, HoldsTag::class.java) }
        StateJson.fingerprint(HoldsTag::class.java, v2Tag).assert()
            .isNotEqualTo(StateJson.fingerprint(HoldsTag::class.java))

        val v2Open = renamed(OpenBase::class.java, OpenBaseV2::class.java)
        val openJson = StateJson.mapper.writeValueAsString(OpenBase(1))
        assertThrows<InvalidTypeIdException> { v2Open.readValue(openJson, OpenBase::class.java) }
        StateJson.fingerprint(OpenBase::class.java, v2Open).assert()
            .isNotEqualTo(StateJson.fingerprint(OpenBase::class.java))

        val v2Lines = renamed(Payment.Lines::class.java, LinesV2::class.java)
        val lines = Payment.Lines().apply { add("a") }
        assertRenamedFailsAndDiffers(HoldsLines(lines), HoldsLines::class.java, v2Lines)
        assertRenamedFailsAndDiffers(HoldsLinesList(listOf(lines)), HoldsLinesList::class.java, v2Lines)
    }

    @Test
    fun `renaming the type id of a boxed value-class subtype invalidates snapshots and changes the fingerprint`() {
        val v2Item = renamed(ItemMedium::class.java, ItemMediumV2::class.java)
        val medium = ItemMedium(Item("sku-1"))
        assertRenamedFailsAndDiffers(HoldsItemMediumList(listOf(medium)), HoldsItemMediumList::class.java, v2Item)
        assertRenamedFailsAndDiffers(
            HoldsItemMediumMap(mapOf("a" to medium)),
            HoldsItemMediumMap::class.java,
            v2Item,
        )
        assertRenamedFailsAndDiffers(
            HoldsItemMediumOptional(Optional.of(medium)),
            HoldsItemMediumOptional::class.java,
            v2Item,
        )
        val v2MaybeItem = renamed(MaybeItemMedium::class.java, MaybeItemMediumV2::class.java)
        assertRenamedFailsAndDiffers(
            HoldsNullableMaybeItemMedium(MaybeItemMedium(Item("sku-1"))),
            HoldsNullableMaybeItemMedium::class.java,
            v2MaybeItem,
        )

        val v2Items = renamed(ItemsMedium::class.java, ItemsMediumV2::class.java)
        val itemsMedium = ItemsMedium(listOf(Item("sku-1")))
        assertRenamedFailsAndDiffers(
            HoldsItemsMediumList(listOf(itemsMedium)),
            HoldsItemsMediumList::class.java,
            v2Items,
        )

        val v2Ok = renamed(Ok::class.java, OkV2::class.java)
        val okList = HoldsOkList(listOf(Ok(listOf(InnerPoly.One(1)))))
        assertRenamedFailsAndDiffers(okList, HoldsOkList::class.java, v2Ok)

        // Value-class subtype wrapping an inner polymorphic type records its outer discriminator.
        StateJson.shape(HoldsOkInnerPoly::class.java).assert().isEqualTo(
            "{held:java.util.List<oneOf(PROPERTY kind;ok:oneOf(PROPERTY type;one:{x:int},two:{y:int}))>}",
        )
        StateJson.fingerprint(HoldsOkInnerPoly::class.java, v2Ok).assert()
            .isNotEqualTo(StateJson.fingerprint(HoldsOkInnerPoly::class.java))
    }

    @Test
    fun `single-subtype shapes, numbering, overrides and controls match Jackson`() {
        // An interface with one subtype and that subtype declared as itself write the same JSON and share one shape.
        StateJson.shape(Solo.Only::class.java).assert().isEqualTo(StateJson.shape(Solo::class.java))
        StateJson.fingerprint(Solo.Only::class.java).assert().isEqualTo(StateJson.fingerprint(Solo::class.java))

        // Declared as itself, a subtype carries the id its own serializer writes, not a supertype's alias.
        StateJson.mapper.writeValueAsString(ListedAsOther(1)).assert().isEqualTo("""{"kind":"own","x":1}""")
        StateJson.shape(ListedAsOther::class.java).assert().isEqualTo("oneOf(PROPERTY kind;own:{x:int})")
        StateJson.shape(Aliased::class.java).assert().isEqualTo("oneOf(PROPERTY kind;listed:{x:int})")

        // Two plain properties and a list of the same concrete subtype share #1.
        StateJson.shape(HoldsTwoCards::class.java).assert().isEqualTo(
            "{a:oneOf(PROPERTY kind;card:{number:java.lang.String}),b:#1,c:java.util.List<#1>}",
        )
        StateJson.shape(HoldsSelfSubList::class.java).assert().isEqualTo(
            "{held:java.util.List<oneOf(PROPERTY kind;node:{next:#1})>}",
        )

        // Property-level overrides and NONE.
        StateJson.shape(PropOverrides::class.java).assert().isEqualTo(
            "{classed:oneOf(PROPERTY @class;${Payment.Card::class.java.name}:{number:java.lang.String})," +
                "external:oneOf(EXTERNAL_PROPERTY ext;card:{number:java.lang.String})," +
                "plain:{number:java.lang.String}}",
        )
        StateJson.shape(PlainLines::class.java).assert().isEqualTo(
            "{direct:${Payment.Lines::class.java.name}<java.lang.String>," +
                "listed:java.util.List<${Payment.Lines::class.java.name}<java.lang.String>>}",
        )
        // A container with contentUsing differs in body from a plain one of the same class, so they do not share #1.
        StateJson.shape(ContentSerializedLines::class.java).assert().isEqualTo(
            "{plain:oneOf(PROPERTY kind;cards:${Payment.CardLines::class.java.name}" +
                "<oneOf(PROPERTY kind;card:{number:java.lang.String})>)," +
                "serialized:oneOf(PROPERTY kind;cards:${Payment.CardLines::class.java.name}" +
                "<{number:java.lang.String}>)}",
        )

        // Controls: CUSTOM, DEDUCTION, map key, EnumSet, @JsonSubTypes-only property on container, platform type.
        StateJson.shape(CustomPoly.One::class.java).assert().isEqualTo("oneOf(PROPERTY kind;{x:int})")
        StateJson.shape(DeducedPoly.One::class.java).assert().isEqualTo("{x:int}")
        StateJson.shape(CardKey::class.java).assert()
            .isEqualTo("{held:java.util.Map<{number:java.lang.String},java.lang.Integer>}")
        StateJson.mapper.writeValueAsString(HoldsEnumSet(EnumSet.of(Payment.Level.LOW))).assert()
            .isEqualTo("""{"held":["LOW"]}""")
        StateJson.shape(HoldsEnumSet::class.java).assert()
            .isEqualTo("{held:java.util.EnumSet<enum(HIGH,LOW)>}")
        val lines = Payment.Lines().apply { add("a") }
        StateJson.mapper.writeValueAsString(SubTypesOnlyLines(listOf(lines))).assert()
            .isEqualTo("""{"held":[["lines",["a"]]]}""")
        StateJson.shape(SubTypesOnlyLines::class.java).assert().isEqualTo(
            "{held:java.util.List<oneOf(PROPERTY kind;lines:${Payment.Lines::class.java.name}<java.lang.String>)>}",
        )
        StateJson.shape(OnPair::class.java).assert()
            .isEqualTo("{held:kotlin.Pair<{x:int},java.lang.Integer>}")
    }

    private fun renamed(target: Class<*>, mixIn: Class<*>): JsonMapper =
        StateJson.mapper.rebuild().addMixIn(target, mixIn).build()

    private fun <T : Any> assertRenamedFailsAndDiffers(value: T, type: Class<T>, v2: JsonMapper) {
        val json = StateJson.mapper.writeValueAsString(value)
        StateJson.mapper.readValue(json, type).assert().describedAs("v1 round-trip of $json").isEqualTo(value)
        assertThrows<InvalidTypeIdException>("v2 reading $json") { v2.readValue(json, type) }
        StateJson.fingerprint(type, v2).assert().describedAs("fingerprint of ${type.simpleName}")
            .isNotEqualTo(StateJson.fingerprint(type))
    }
}
