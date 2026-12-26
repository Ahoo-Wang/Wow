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

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.manifest.tools.ValueClassPayloads.ANY_OBJECT
import me.ahoo.wow.manifest.tools.ValueClassPayloads.NOT_OVERRIDABLE
import me.ahoo.wow.manifest.tools.ValueClassPayloads.outcomeOf
import me.ahoo.wow.manifest.tools.ValueClassRow.Companion.READ
import me.ahoo.wow.manifest.tools.ValueClassRow.Companion.kept
import me.ahoo.wow.manifest.tools.ValueClassRow.Companion.refused
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.exc.UnrecognizedPropertyException
import java.util.Optional

/**
 * A value class within another, within what a `@JsonValue` function gives, beside a class's properties or under a type
 * id that its property gives (#11049): what stands around it decides whether it is written whole and reads back.
 */
class ValueClassNestingTest {
    data class Item(val sku: String)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Payment

    @JsonTypeName("card")
    data class Card(val number: String) : Payment
    data class Page<T>(val head: T)

    @JvmInline
    value class Items(val all: List<Item>)

    @JvmInline
    value class ByName(val all: Map<String, Item>)

    @JvmInline
    value class Box<T>(val value: T)

    @JvmInline
    value class Tender(val payment: Payment)

    /** Written as its function says, and read by it. */
    @JvmInline
    value class ItemByFunction(val item: Item) {
        @JsonValue
        fun json(): String = "sku:${item.sku}"

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: String): ItemByFunction = ItemByFunction(Item(json.removePrefix("sku:")))
        }
    }

    /** No value class, written as its member. */
    data class Sku
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val parts: List<String>)

    // A subtype that holds another value class.

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Outcome<out T>

    @JvmInline
    @JsonTypeName("ok")
    value class Ok<T>(val value: T) : Outcome<T>

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Medium

    /** It holds the item, the function of what it is declared as not asked. */
    @JvmInline
    @JsonTypeName("function")
    value class FunctionMedium(val value: ItemByFunction) : Medium

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface OwnMedium

    @JvmInline
    @JsonTypeName("own")
    value class OwnFunctionMedium(val item: Item) : OwnMedium {
        @JsonValue
        fun json(): Item = item

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(item: Item): OwnFunctionMedium = OwnFunctionMedium(item)
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Nested

    @JvmInline
    @JsonTypeName("inner")
    value class Inner(val item: Item) : Nested

    /** It holds the item, the type id of what it is declared as not asked. */
    @JvmInline
    @JsonTypeName("outer")
    value class OverInner(val inner: Inner) : Nested

    data class OfItemsOutcomes(val v: List<Outcome<Items>>)
    data class OfByNameOutcomes(val v: List<Outcome<ByName>>)
    data class OfBoxOutcomes(val v: List<Outcome<Box<Item>>>)
    data class OfNestedOutcome(val v: Outcome<Box<Items>>)
    data class OfSkuOutcome(val v: Outcome<Sku>)
    data class OfFunctionOutcomes(val v: List<Outcome<ItemByFunction>>)
    data class OfBoxedFunctionOutcome(val v: Outcome<Box<ItemByFunction>>)
    data class OfFunctionMedium(val v: Medium)
    data class OfOwnFunctionMedium(val v: OwnMedium)
    data class OfSubtypeOutcomes(val v: List<Outcome<Ok<Item>>>)
    data class OfBoxedSubtypeOutcome(val v: Outcome<Box<Ok<Item>>>)
    data class OfMediumOutcome(val v: Outcome<FunctionMedium>)
    data class OfNested(val v: Nested, val a: List<Nested>)

    @TestFactory
    fun `a subtype over another value class builds, but for one whose function is asked`() = listOf(
        kept(OfItemsOutcomes(listOf(Ok(Items(listOf(Item("s")))))), Ok::class.java, Items::class.java),
        kept(OfByNameOutcomes(listOf(Ok(ByName(mapOf("a" to Item("s")))))), Ok::class.java, ByName::class.java),
        kept(OfBoxOutcomes(listOf(Ok(Box(Item("s"))))), Ok::class.java, Box::class.java),
        kept(OfNestedOutcome(Ok(Box(Items(listOf(Item("s")))))), Ok::class.java),
        kept(OfSkuOutcome(Ok(Sku(listOf("s")))), Ok::class.java),
        kept(OfFunctionMedium(FunctionMedium(ItemByFunction(Item("s")))), FunctionMedium::class.java),
        refused(OfFunctionOutcomes(listOf(Ok(ItemByFunction(Item("s"))))), Ok::class.java, NO_TYPE_ID),
        refused(OfBoxedFunctionOutcome(Ok(Box(ItemByFunction(Item("s"))))), Ok::class.java, NO_TYPE_ID),
        refused(OfOwnFunctionMedium(OwnFunctionMedium(Item("s"))), OwnFunctionMedium::class.java, NO_TYPE_ID),
        // Boxed, a subtype is asked its own type id, which has no place beside this one's.
        refused(OfSubtypeOutcomes(listOf(Ok(Ok(Item("s"))))), Ok::class.java, NOT_READ),
        refused(OfBoxedSubtypeOutcome(Ok(Box(Ok(Item("s"))))), Ok::class.java, NOT_READ),
        refused(
            OfMediumOutcome(Ok(FunctionMedium(ItemByFunction(Item("s"))))),
            FunctionMedium::class.java,
            NOT_READ,
        ),
        kept(
            OfNested(OverInner(Inner(Item("s"))), listOf(Inner(Item("s")), OverInner(Inner(Item("t"))))),
            Inner::class.java,
            OverInner::class.java,
        ),
    ).flatMap { it.tests() }

    // What a function gives.

    @JvmInline
    value class GivesList(val id: String) {
        @JsonValue
        fun json(): List<Payment> = listOf(Card(id))

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: List<Payment>): GivesList = GivesList((json.single() as Card).number)
        }
    }

    @JvmInline
    value class GivesMap(val id: String) {
        @JsonValue
        fun json(): Map<String, Payment> = mapOf("a" to Card(id))

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: Map<String, Payment>): GivesMap = GivesMap((json.values.single() as Card).number)
        }
    }

    @JvmInline
    value class GivesOptional(val id: String) {
        @JsonValue
        fun json(): Optional<Payment> = Optional.of(Card(id))

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: Optional<Payment>): GivesOptional = GivesOptional((json.get() as Card).number)
        }
    }

    @JvmInline
    value class GivesListsInArray(val id: String) {
        @JsonValue
        fun json(): Array<List<Payment>> = arrayOf(listOf(Card(id)))

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: Array<List<Payment>>): GivesListsInArray =
                GivesListsInArray((json.single().single() as Card).number)
        }
    }

    @JvmInline
    value class GivesPage(val id: String) {
        @JsonValue
        fun json(): Page<Payment> = Page(Card(id))

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: Page<Payment>): GivesPage = GivesPage((json.head as Card).number)
        }
    }

    @JvmInline
    value class GivesBoxes(val id: String) {
        @JsonValue
        fun json(): List<Box<Payment>> = listOf(Box(Card(id)))

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: List<Box<Payment>>): GivesBoxes = GivesBoxes((json.single().value as Card).number)
        }
    }

    /** Boxed, as a nullable one of any value is. */
    @JvmInline
    value class GivesMaybeBox(val id: String) {
        @JsonValue
        fun json(): Box<Payment>? = Box(Card(id))

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: Box<Payment>?): GivesMaybeBox = GivesMaybeBox((json!!.value as Card).number)
        }
    }

    @JvmInline
    value class GivesPayment(val id: String) {
        @JsonValue
        fun json(): Payment = Card(id)

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: Payment): GivesPayment = GivesPayment((json as Card).number)
        }
    }

    @JvmInline
    value class GivesArray(val id: String) {
        @JsonValue
        fun json(): Array<Payment> = arrayOf(Card(id))

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: Array<Payment>): GivesArray = GivesArray((json.single() as Card).number)
        }
    }

    data class HasPayment(val payment: Payment)

    @JvmInline
    value class GivesHolders(val id: String) {
        @JsonValue
        fun json(): List<HasPayment> = listOf(HasPayment(Card(id)))

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: List<HasPayment>): GivesHolders = GivesHolders((json.single().payment as Card).number)
        }
    }

    @JvmInline
    value class GivesTender(val id: String) {
        @JsonValue
        fun json(): Tender = Tender(Card(id))

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: Tender): GivesTender = GivesTender((json.payment as Card).number)
        }
    }

    @JvmInline
    value class GivesTenders(val id: String) {
        @JsonValue
        fun json(): List<Tender> = listOf(Tender(Card(id)))

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: List<Tender>): GivesTenders = GivesTenders((json.single().payment as Card).number)
        }
    }

    /** The JVM holds a property of it as a payment, whose type id Jackson would write beside the text. */
    @JvmInline
    value class PaymentByFunction(val payment: Payment) {
        @JsonValue
        fun json(): String = (payment as Card).number

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: String): PaymentByFunction = PaymentByFunction(Card(json))
        }
    }

    @JvmInline
    value class PaymentsByFunction(val payments: List<Payment>) {
        @JsonValue
        fun json(): String = (payments.single() as Card).number

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: String): PaymentsByFunction = PaymentsByFunction(listOf(Card(json)))
        }
    }

    data class OfGivesList(val v: GivesList)
    data class OfGivesLists(val v: List<GivesList>)
    data class OfGivesMap(val v: GivesMap)
    data class OfGivesOptional(val v: GivesOptional)
    data class OfGivesListsInArray(val v: GivesListsInArray)
    data class OfGivesPage(val v: GivesPage)
    data class OfGivesBoxes(val v: GivesBoxes)
    data class OfGivesMaybeBox(val v: GivesMaybeBox)
    data class OfPaymentByFunction(val v: PaymentByFunction)
    data class OfMaybePaymentByFunction(val v: PaymentByFunction?)
    data class OfGivesPayment(val v: GivesPayment, val a: List<GivesPayment>)
    data class OfGivesArray(val v: GivesArray, val a: List<GivesArray>)
    data class OfGivesHolders(val v: GivesHolders)
    data class OfGivesTender(val v: GivesTender)
    data class OfGivesTenders(val v: GivesTenders)
    data class OfPaymentsByFunction(val v: PaymentsByFunction)
    data class OfPaymentsInContainers(
        val v: List<PaymentByFunction>,
        val m: Map<String, PaymentByFunction>,
        val o: Optional<PaymentByFunction>,
    )

    @TestFactory
    fun `a function that gives a container of a polymorphic type is refused, and one that gives the type builds`() =
        listOf(
            refused(OfGivesList(GivesList("4111")), GivesList::class.java, BY_CLASS),
            refused(OfGivesLists(listOf(GivesList("4111"))), GivesList::class.java, BY_CLASS),
            refused(OfGivesMap(GivesMap("4111")), GivesMap::class.java, BY_CLASS),
            refused(OfGivesOptional(GivesOptional("4111")), GivesOptional::class.java, BY_CLASS),
            refused(OfGivesListsInArray(GivesListsInArray("4111")), GivesListsInArray::class.java, BY_CLASS),
            refused(OfGivesPage(GivesPage("4111")), GivesPage::class.java, BY_CLASS),
            refused(OfGivesBoxes(GivesBoxes("4111")), GivesBoxes::class.java, BY_CLASS),
            refused(OfGivesMaybeBox(GivesMaybeBox("4111")), GivesMaybeBox::class.java, BY_CLASS),
            refused(OfPaymentByFunction(PaymentByFunction(Card("4111"))), PaymentByFunction::class.java, NO_TYPE_ID),
            refused(OfMaybePaymentByFunction(PaymentByFunction(Card("1"))), PaymentByFunction::class.java, NO_TYPE_ID),
            kept(OfGivesPayment(GivesPayment("1"), listOf(GivesPayment("2"))), GivesPayment::class.java),
            kept(OfGivesArray(GivesArray("1"), listOf(GivesArray("2"))), GivesArray::class.java),
            kept(OfGivesHolders(GivesHolders("4111")), GivesHolders::class.java),
            kept(OfGivesTender(GivesTender("4111")), GivesTender::class.java),
            kept(OfGivesTenders(GivesTenders("4111")), GivesTenders::class.java),
            kept(OfPaymentsByFunction(PaymentsByFunction(listOf(Card("4111")))), PaymentsByFunction::class.java),
            kept(
                PaymentByFunction(Card("1")).let {
                    OfPaymentsInContainers(listOf(it), mapOf("a" to it), Optional.of(it))
                },
                PaymentByFunction::class.java,
            ),
        ).flatMap { it.tests() }

    // Given by the `@JsonValue` member of a class that is no value class and is written under a type id.

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Res<out T>

    @JsonTypeName("done")
    data class Done<T>
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: T) : Res<T>

    /** With no type id but the one that a property gives. */
    data class Given<T>
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: T)

    @Target(AnnotationTarget.FIELD)
    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    @JsonSubTypes(JsonSubTypes.Type(Given::class, name = "given"))
    annotation class ListsGiven

    data class OfBareBoxRes(val v: Res<BareBox>, val a: List<Res<BareBox>>, val d: Done<BareBox>)
    data class OfItemsRes(val v: Res<Items>)
    data class OfByNameRes(val v: Res<ByName>)
    data class OfNestedRes(val v: Res<Box<Items>>)
    data class OfOptionalRes(val v: Res<Optional<BareBox>>)
    data class OfLongRes(val v: Res<BareLong>)
    data class OfTendersRes(val v: Res<List<Tender>>)
    data class OfTenderRes(val v: Res<Tender>)
    data class OfTenderDone(val v: Done<Tender>)
    data class OfBoxedTenderRes(val v: Res<Box<Tender>>)
    data class OfOptionalTenderRes(val v: Res<Optional<Tender>>)
    data class OfSubtypeRes(val v: Res<Ok<Item>>)
    data class OfFunctionRes(val v: Res<ItemByFunction>)
    data class OfMaybeRes(val v: Res<BareMaybe>)
    data class OfEmptyRes(val v: Res<BareOptional>)
    data class OfTextRes(val v: Res<BareText>)
    data class OfIntRes(val v: Res<Box<Int>>)
    data class OfGivenRes(val v: Res<Given<Tender>>)
    data class OfGivenOutcome(val v: Outcome<Given<BareBox>>)
    data class OfGivenTenderOutcome(val v: Outcome<Given<Tender>>)
    data class OfGiven(@field:ListsGiven val v: Given<BareBox>, @field:ListsGiven val a: List<Given<BareBox>>)
    data class OfGivenTender(@field:ListsGiven val v: Given<Tender>)
    data class OfGivenTenders(@field:ListsGiven val v: List<Given<Tender>>)
    data class OfUntypedGiven(val v: Given<Tender>, val a: List<Given<BareText>>)

    @TestFactory
    fun `a value class that a member gives under a type id builds where it leaves that one its place`(): List<DynamicTest> {
        val box = BareBox(Item("s"))
        val tender = Tender(Card("4111"))
        val done = Done::class.java
        val given = Given::class.java
        return listOf(
            kept(OfBareBoxRes(Done(box), listOf(Done(box)), Done(box)), done),
            kept(OfItemsRes(Done(Items(listOf(Item("s"))))), done),
            kept(OfByNameRes(Done(ByName(mapOf("a" to Item("s"))))), done),
            kept(OfNestedRes(Done(Box(Items(listOf(Item("s")))))), done),
            kept(OfLongRes(Done(BareLong(7))), done),
            kept(OfTendersRes(Done(listOf(tender))), done),
            refused(OfTenderRes(Done(tender)), Tender::class.java, OF_ITS_OWN),
            refused(OfTenderDone(Done(tender)), Tender::class.java, OF_ITS_OWN),
            refused(OfBoxedTenderRes(Done(Box(tender))), Tender::class.java, OF_ITS_OWN),
            refused(OfOptionalTenderRes(Done(Optional.of(tender))), Tender::class.java, OF_ITS_OWN),
            refused(OfSubtypeRes(Done(Ok(Item("s")))), Ok::class.java, OF_ITS_OWN),
            refused(OfFunctionRes(Done(ItemByFunction(Item("s")))), ItemByFunction::class.java, NO_TYPE_ID),
            refused(OfMaybeRes(Done(BareMaybe(null))), BareMaybe::class.java, "may be written as null"),
            refused(
                OfEmptyRes(Done(BareOptional(Optional.empty()))),
                BareOptional::class.java,
                "may be written as null",
            ),
            refused(OfOptionalRes(Done(Optional.empty())), BareBox::class.java, "may be written as null"),
            refused(OfTextRes(Done(BareText("a"))), BareText::class.java, WITHOUT_ONE),
            refused(OfIntRes(Done(Box(7))), Box::class.java, WITHOUT_ONE),
            // Through another class of such a member.
            refused(OfGivenRes(Done(Given(tender))), Tender::class.java, OF_ITS_OWN),
            kept(OfGivenOutcome(Ok(Given(box))), Ok::class.java, given),
            refused(OfGivenTenderOutcome(Ok(Given(tender))), Ok::class.java, NOT_READ),
            // Under the type id that a property gives, or none.
            kept(OfGiven(Given(box), listOf(Given(box))), given, places = listOf("${OfGiven::class.java.name}#a")),
            refused(OfGivenTender(Given(tender)), Tender::class.java, OF_ITS_OWN),
            refused(OfGivenTenders(listOf(Given(tender))), Tender::class.java, OF_ITS_OWN),
            kept(OfUntypedGiven(Given(tender), listOf(Given(BareText("a")))), given),
        ).flatMap { it.tests() }
    }

    // Beside a class's properties.

    @JvmInline
    value class Code(val text: String) {
        @JsonValue
        fun json(): String = "c-$text"

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: String): Code = Code(json.removePrefix("c-"))
        }
    }

    @JvmInline
    value class UnreadCode(val text: String) {
        @JsonValue
        fun json(): String = "c-$text"
    }

    @JvmInline
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonTypeName("typed")
    value class Typed(val item: Item)

    /** Its setter's parameter is a text to the JVM. */
    class AnyByFunction(val id: String) {
        private val held = LinkedHashMap<String, Code>()

        @JsonAnyGetter
        fun more(): Map<String, Code> = held

        @JsonAnySetter
        fun put(name: String, value: Code) {
            held[name] = value
        }
    }

    class AnyUnread(val id: String) {
        @get:JsonAnyGetter
        @field:JsonAnySetter
        var more: Map<String, UnreadCode> = LinkedHashMap()
    }

    class AnyTyped(val id: String) {
        @get:JsonAnyGetter
        @field:JsonAnySetter
        var more: Map<String, Typed> = LinkedHashMap()
    }

    open class AnyOf<T>(val id: String) {
        @get:JsonAnyGetter
        @field:JsonAnySetter
        var more: Map<String, T> = LinkedHashMap()
    }

    /** What it holds is its supertype's to name. */
    class AnyOfUnread(id: String) : AnyOf<List<UnreadCode>>(id)

    class AnyCodes(val id: String) {
        @get:JsonAnyGetter
        @field:JsonAnySetter
        var more: Map<String, Code> = LinkedHashMap()
    }

    class AnyBoxes(val id: String) {
        @get:JsonAnyGetter
        @field:JsonAnySetter
        var more: Map<String, Box<Payment>> = LinkedHashMap()
    }

    /** Its setter takes any value, which its class makes a code. */
    class AnyByText(val id: String) {
        private val held = LinkedHashMap<String, Code>()

        @JsonAnyGetter
        fun more(): Map<String, Code> = held

        @JsonAnySetter
        fun put(name: String, value: String) {
            held[name] = Code.of(value)
        }
    }

    /** Its setter reads what no getter of its writes so. */
    class AnyWrittenAsText(val id: String) {
        private val held = LinkedHashMap<String, Code>()

        @JsonAnyGetter
        fun more(): Map<String, String> = held.mapValues { it.value.json() }

        @JsonAnySetter
        fun put(name: String, value: Code) {
            held[name] = value
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface ListMedium

    @JvmInline
    @JsonTypeName("items")
    value class ItemsMedium(val all: List<Item>) : ListMedium

    /** Its setter's parameter is a list to the JVM, and its getter writes a type id around it. */
    class AnyBySubtype(val id: String) {
        private val held = LinkedHashMap<String, ListMedium>()

        @JsonAnyGetter
        fun more(): Map<String, ListMedium> = held

        @JsonAnySetter
        fun put(name: String, value: ItemsMedium) {
            held[name] = value
        }
    }

    class AnyBySubtypes(val id: String) {
        private val held = LinkedHashMap<String, ItemsMedium>()

        @JsonAnyGetter
        fun more(): Map<String, ItemsMedium> = held

        @JsonAnySetter
        fun put(name: String, value: ItemsMedium) {
            held[name] = value
        }
    }

    class AnyByMedium(val id: String) {
        private val held = LinkedHashMap<String, ListMedium>()

        @JsonAnyGetter
        fun more(): Map<String, ListMedium> = held

        @JsonAnySetter
        fun put(name: String, value: ListMedium) {
            held[name] = value
        }
    }

    /** Of no type id: its setter's list is what its getter writes. */
    class AnyByItems(val id: String) {
        private val held = LinkedHashMap<String, Items>()

        @JsonAnyGetter
        fun more(): Map<String, Items> = held

        @JsonAnySetter
        fun put(name: String, value: Items) {
            held[name] = value
        }
    }

    /** Its setter is a constructor's parameter, of which Jackson's own name is empty. */
    class AnyByParameter(val id: String, @JsonAnySetter more: Map<String, UnreadCode>) {
        private val held = more.size
        fun size(): Int = held
    }

    class AnyOnlyWritten(val id: String) {
        @JsonAnyGetter
        fun more(): Map<String, Typed> = mapOf("a" to Typed(Item(id)))
    }

    class AnyOnlyWrittenCodes(val id: String) {
        @JsonAnyGetter
        fun more(): Map<String, UnreadCode> = mapOf("a" to UnreadCode(id))
    }

    /** Events and commands whose `@JsonAnySetter` is held to lossless JSON shapes (#11115). */
    private val anySetterRefused = listOf(ValueClassPayload.EVENT, ValueClassPayload.COMMAND)

    /** Kept for value-class nesting, while events/commands refuse typed `@JsonAnySetter` values (#11115). */
    private fun keptExceptStoredAnySetter(value: Any, vararg declared: Class<*>): List<DynamicTest> {
        val type = value.javaClass
        val schemas = declared.associate { it.name to ANY_OBJECT }
        return ValueClassPayload.entries.map { payload ->
            DynamicTest.dynamicTest("${type.simpleName}, ${payload.name.lowercase()}") {
                val outcome = outcomeOf(type, payload, schemas)
                if (payload in anySetterRefused) {
                    outcome.orEmpty().assert().contains("@JsonAnySetter", "JsonNode")
                } else {
                    outcome.assert().describedAs("refused").isNull()
                }
            }
        } + DynamicTest.dynamicTest("${type.simpleName}, read back") {
            ValueClassPayloads.readsBack(value).assert().isTrue()
        }
    }

    private fun keptAnyCodes(): List<DynamicTest> =
        keptExceptStoredAnySetter(AnyCodes("1").also { it.more = mapOf("a" to Code("t")) }, Code::class.java)

    private fun keptAnyByText(): List<DynamicTest> =
        keptExceptStoredAnySetter(AnyByText("1").also { it.put("a", "c-t") }, Code::class.java)

    private fun keptAnyBoxes(): List<DynamicTest> =
        keptExceptStoredAnySetter(AnyBoxes("1").also { it.more = mapOf("a" to Box(Card("4111"))) }, Box::class.java)

    private fun keptAnyByMedium(medium: ItemsMedium): List<DynamicTest> =
        keptExceptStoredAnySetter(AnyByMedium("1").also { it.put("a", medium) }, ItemsMedium::class.java)

    private fun keptAnyByItems(medium: ItemsMedium): List<DynamicTest> =
        keptExceptStoredAnySetter(AnyByItems("1").also { it.put("a", Items(medium.all)) }, Items::class.java)

    @TestFactory
    fun `a value beside a class's properties is held to the same`(): List<DynamicTest> {
        fun more(type: Class<*>) = "${type.name}#more"
        return listOf(
            refused(
                AnyByFunction("1").also { it.put("a", Code("t")) },
                Code::class.java,
                "is a parameter of the @JsonAnySetter function of its class",
                READ,
                more(AnyByFunction::class.java),
            ),
            refused(
                AnyWrittenAsText("1").also { it.put("a", Code("t")) },
                Code::class.java,
                "is a parameter of the @JsonAnySetter function of its class",
                READ,
                more(AnyWrittenAsText::class.java),
            ),
            refused(
                AnyByParameter("1", mapOf("a" to UnreadCode("t"))),
                UnreadCode::class.java,
                "it has no @JsonCreator",
                READ,
                more(AnyByParameter::class.java),
            ),
            refused(
                AnyUnread("1").also { it.more = mapOf("a" to UnreadCode("t")) },
                UnreadCode::class.java,
                "it has no @JsonCreator",
                READ,
                more(AnyUnread::class.java),
            ),
            refused(
                AnyOfUnread("1").also { it.more = mapOf("a" to listOf(UnreadCode("t"))) },
                UnreadCode::class.java,
                "it has no @JsonCreator",
                READ,
                more(AnyOfUnread::class.java),
            ),
            refused(
                AnyTyped("1").also { it.more = mapOf("a" to Typed(Item("t"))) },
                Typed::class.java,
                "declares a type id",
                place = more(AnyTyped::class.java),
                isRead = true,
            ),
        ).flatMap { it.tests() } + keptAnyCodes() + keptAnyByText() + keptAnyBoxes()
    }

    @TestFactory
    fun `a subtype that a setter beside a class's properties takes is read without its type id`(): List<DynamicTest> {
        fun refusedOf(value: Any) = refused(
            value,
            ItemsMedium::class.java,
            "is a parameter of the @JsonAnySetter function of its class",
            READ,
            "${value.javaClass.name}#more",
        )
        val medium = ItemsMedium(listOf(Item("t")))
        return listOf(
            refusedOf(AnyBySubtype("1").also { it.put("a", medium) }),
            refusedOf(AnyBySubtypes("1").also { it.put("a", medium) }),
        ).flatMap { it.tests() } + keptAnyByMedium(medium) + keptAnyByItems(medium)
    }

    /** A class that only writes them is no state's, event's or command's, which the build refuses for that. */
    @Test
    fun `a value that is only written beside a class's properties is held to its type id alone`() {
        val declared = mapOf(Typed::class.java.name to ANY_OBJECT, UnreadCode::class.java.name to ANY_OBJECT)
        listOf(ValueClassPayload.REQUEST, ValueClassPayload.RESPONSE).forEach { payload ->
            listOf(emptyMap(), declared).forEach { overrides ->
                outcomeOf(AnyOnlyWritten::class.java, payload, overrides).orEmpty().assert().describedAs("$payload")
                    .contains("${AnyOnlyWritten::class.java.name}#more", "declares a type id", NOT_OVERRIDABLE)
            }
            outcomeOf(AnyOnlyWrittenCodes::class.java, payload, declared).assert().describedAs("$payload").isNull()
        }
    }

    // Under a type id that a property gives, of a type that has none.

    sealed interface Bare
    data class BareItem(val sku: String) : Bare

    @JvmInline
    value class BareBox(val item: Item) : Bare

    sealed interface BareOfText

    @JvmInline
    value class BareText(val text: String) : BareOfText

    sealed interface BareOfLong

    @JvmInline
    value class BareLong(val number: Long) : BareOfLong

    sealed interface BareOfMaybe

    @JvmInline
    value class BareMaybe(val item: Item?) : BareOfMaybe

    sealed interface BareOfOptional

    @JvmInline
    value class BareOptional(val item: Optional<Item>) : BareOfOptional

    sealed interface BareOfPayment

    @JvmInline
    value class BarePayment(val payment: Payment) : BareOfPayment

    sealed interface BareOfFunction

    @JvmInline
    value class BareFunction(val item: Item) : BareOfFunction {
        @JsonValue
        fun json(): Item = item

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(item: Item): BareFunction = BareFunction(item)
        }
    }

    /** It turns off the type id that its supertype gives, and is written as its text alone. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Turned

    @JvmInline
    @JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
    value class TurnedOff(val text: String) : Turned

    @JvmInline
    value class OverBare(val bare: BareOfText)

    @JvmInline
    value class OverBares(val all: List<BareOfText>)

    @Target(AnnotationTarget.FIELD)
    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    annotation class Named

    @JvmInline
    value class Codes(val all: List<Long>)

    @JvmInline
    value class Groups(val all: List<Codes>)

    @JvmInline
    value class Tags(val all: List<Any>)

    @JvmInline
    value class TagGroups(val all: List<Tags>)

    sealed interface Shape

    @JvmInline
    value class GroupShape(val all: List<Codes>) : Shape

    @JvmInline
    value class Each<T>(val all: List<T>) : List<T> by all

    /** The same, which lists the subtypes, as a schema of them asks. */
    @Target(AnnotationTarget.FIELD)
    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    @JsonSubTypes(
        JsonSubTypes.Type(BareBox::class, name = "box"),
        JsonSubTypes.Type(BareItem::class, name = "item"),
    )
    annotation class Listed

    @Target(AnnotationTarget.FIELD)
    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    @JsonSubTypes(JsonSubTypes.Type(GroupShape::class, name = "groups"))
    annotation class ShapeListed

    @Target(AnnotationTarget.FIELD)
    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    @JsonSubTypes(JsonSubTypes.Type(Given::class, name = "given"))
    annotation class GivenListed

    data class OfBareBox(@field:Listed val v: Bare, @field:Listed val a: List<Bare>, @field:Listed val n: Bare?)
    data class OfGivenGroups(
        @field:GivenListed val v: Given<Groups>,
        @field:GivenListed val all: List<Given<Groups>>,
    )

    data class OfGivenTagGroups(@field:GivenListed val v: Given<TagGroups>)
    data class OfGroupShape(@field:ShapeListed val v: Shape)
    data class OfGivenBoxItems(@field:GivenListed val v: Given<Box<Items>>)
    data class OfBoxedEachCollection(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, property = "t")
        val v: List<Box<Each<Collection<String>>>>,
    )

    data class OfEachAny(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
        @field:JsonSubTypes(JsonSubTypes.Type(BareItem::class, name = "item"))
        val v: Each<Any>,
    )
    data class OfBareText(@field:Named val v: BareOfText)
    data class OfBareTexts(@field:Named val v: List<BareOfText>)
    data class OfBareTextByKey(@field:Named val v: Map<String, BareOfText>)
    data class OfBareTextOptional(@field:Named val v: Optional<BareOfText>)
    data class OfBareLong(@field:Named val v: BareOfLong)
    data class OfBareMaybe(@field:Named val v: BareOfMaybe)
    data class OfBareOptional(@field:Named val v: BareOfOptional)
    data class OfBarePayment(@field:Named val v: BareOfPayment)
    data class OfBareFunction(@field:Named val v: BareOfFunction)
    data class OfOverBare(@field:Named val v: OverBare)
    data class OfOverBares(@field:Named val v: OverBares)
    data class OfOverBareList(@field:Named val v: List<OverBare>)
    data class OfItself(@field:Named val v: BareBox)
    data class OfDeduced(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.DEDUCTION)
        @field:JsonSubTypes(JsonSubTypes.Type(BareBox::class))
        val v: Bare,
    )

    data class OfExisting(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "sku")
        val v: Bare,
    )

    data class OfTurnedOff(val v: Turned)
    data class OfTurnedOffItself(val v: TurnedOff)

    @TestFactory
    fun `a value class under a type id that its property gives is held to it as to one of its supertype's`() = listOf(
        kept(
            OfBareBox(BareBox(Item("s")), listOf(BareBox(Item("s")), BareItem("t")), null),
            BareBox::class.java,
            places = listOf("${OfBareBox::class.java.name}#a"),
        ),
        kept(
            OfGivenGroups(Given(Groups(listOf(Codes(listOf(7L))))), listOf(Given(Groups(listOf(Codes(listOf(7L))))))),
            Given::class.java,
            places = listOf("${OfGivenGroups::class.java.name}#all"),
        ),
        kept(
            OfGivenTagGroups(Given(TagGroups(listOf(Tags(listOf(5000000000L, "x")))))),
            Given::class.java,
        ),
        kept(OfGroupShape(GroupShape(listOf(Codes(listOf(7L))))), GroupShape::class.java),
        kept(OfGivenBoxItems(Given(Box(Items(listOf(Item("s")))))), Given::class.java),
        kept(
            OfBoxedEachCollection(listOf(Box(Each(listOf(linkedSetOf("a")))))),
            OfBoxedEachCollection::class.java,
        ),
        kept(OfEachAny(Each(listOf(BareItem("t")))), OfEachAny::class.java),
        refused(OfBareText(BareText("a")), BareText::class.java, NOT_READ),
        refused(OfBareTexts(listOf(BareText("a"))), BareText::class.java, NOT_READ),
        refused(OfBareTextByKey(mapOf("a" to BareText("a"))), BareText::class.java, NOT_READ),
        refused(OfBareTextOptional(Optional.of(BareText("a"))), BareText::class.java, NOT_READ),
        refused(OfBareLong(BareLong(7)), BareLong::class.java, NOT_READ),
        refused(OfBareMaybe(BareMaybe(null)), BareMaybe::class.java, "may be written as null"),
        refused(OfBareOptional(BareOptional(Optional.empty())), BareOptional::class.java, "may be written as null"),
        refused(OfBarePayment(BarePayment(Card("4111"))), BarePayment::class.java, NOT_READ),
        refused(OfBareFunction(BareFunction(Item("s"))), BareFunction::class.java, NO_TYPE_ID),
        refused(OfOverBare(OverBare(BareText("a"))), BareText::class.java, NOT_READ),
        refused(OfOverBares(OverBares(listOf(BareText("a")))), BareText::class.java, NOT_READ),
        refused(OfOverBareList(listOf(OverBare(BareText("a")))), BareText::class.java, NOT_READ),
        refused(OfDeduced(BareBox(Item("s"))), BareBox::class.java, "whose type id is told by a subtype's own"),
        refused(OfExisting(BareBox(Item("s"))), BareBox::class.java, "whose type id is told by a subtype's own"),
        kept(OfItself(BareBox(Item("s")))),
        refused(OfTurnedOff(TurnedOff("a")), TurnedOff::class.java, NOT_READ),
        kept(OfTurnedOffItself(TurnedOff("a"))),
    ).flatMap { it.tests() }

    // Declared as a value class over an Optional, which has the type id where it is not empty.

    data class OfOptionalItself(@field:Named val v: BareOptional)
    data class OfOptionals(@field:Named val v: List<BareOptional>)
    data class OfBoxedOptionals(@field:Named val v: Map<String, Box<Optional<Item>>>)
    data class OfUnnamedOptional(val v: BareOptional)
    data class OfMaybeItself(@field:Named val v: BareMaybe)

    class OfBodyOptional {
        @field:Named
        var v: BareOptional = BareOptional(Optional.empty())
    }

    @TestFactory
    fun `an Optional under a type id that its property gives is refused where its empty one is not read back`(): List<DynamicTest> {
        // The type id that a property gives and that lists no subtypes is that property's class to describe.
        fun refusedEmpty(value: Any, of: Class<*>) =
            refused(value, of, "is written as null where it is empty", READ, declared = listOf(value.javaClass))
        return listOf(
            refusedEmpty(OfOptionalItself(BareOptional(Optional.empty())), BareOptional::class.java),
            refusedEmpty(OfOptionals(listOf(BareOptional(Optional.empty()))), BareOptional::class.java),
            refusedEmpty(OfBoxedOptionals(mapOf("a" to Box(Optional.empty()))), Box::class.java),
            // A setter reads the Optional itself, and a nullable value is told from none.
            kept(OfBodyOptional()),
            kept(OfMaybeItself(BareMaybe(null))),
            // Without a type id it is one of the values that JSON has no way to tell, which the pages list.
            kept(OfUnnamedOptional(BareOptional(Optional.of(Item("s"))))),
        ).flatMap { it.tests() }
    }

    // Under a type id that its property puts beside it.

    @JvmInline
    value class Plain(val item: Item)

    @JvmInline
    value class PlainByConstructor @JsonCreator constructor(val item: Item)

    @JvmInline
    value class PlainByFunction(val item: Item) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(item: Item): PlainByFunction = PlainByFunction(item)
        }
    }

    /** Read by a deserializer of its author's, which is not told of the type id. */
    @JvmInline
    @JsonDeserialize(using = PlainReader::class)
    value class PlainByReader(val item: Item)

    class PlainReader : StdDeserializer<PlainByReader>(PlainByReader::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PlainByReader =
            PlainByReader(p.readValueAs(Item::class.java))
    }

    @Target(AnnotationTarget.FIELD)
    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXTERNAL_PROPERTY, property = "t")
    @JsonSubTypes(JsonSubTypes.Type(Item::class, name = "item"))
    annotation class Beside

    data class OfPlainBeside(@field:Beside val v: Plain)
    data class OfConstructorBeside(@field:Beside val v: PlainByConstructor)
    data class OfFunctionBeside(@field:Beside val v: PlainByFunction)
    data class OfReaderBeside(@field:Beside val v: PlainByReader)

    class PropertyReader : StdDeserializer<Plain>(Plain::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Plain =
            Plain(p.readValueAs(Item::class.java))
    }

    /** The reader is its property's own, which is not told of the type id either. */
    data class OfPropertyReaderBeside(
        @field:Beside
        @field:JsonDeserialize(using = PropertyReader::class)
        val v: Plain,
    )

    /** None is the one to read it by, and none is asked. */
    data class OfPropertyReaderOfTwo(
        @field:Beside
        @field:JsonDeserialize(using = TwoReader::class)
        val v: PlainByTwo,
    )

    @JvmInline
    value class PlainByTwo(val item: Item) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun ofItem(item: Item): PlainByTwo = PlainByTwo(item)

            @JvmStatic
            @JsonCreator
            fun ofItems(items: List<Item>): PlainByTwo = PlainByTwo(items.single())
        }
    }

    class TwoReader : StdDeserializer<PlainByTwo>(PlainByTwo::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PlainByTwo =
            PlainByTwo(p.readValueAs(Item::class.java))
    }

    @TestFactory
    fun `a type id beside a value class is refused whatever reads it`(): List<DynamicTest> {
        // The type id that a class writes beside a property is that class's schema to name.
        fun refusedBeside(value: Any, of: Class<*>, isRead: Boolean = false) = refused(
            value,
            of,
            "its type id beside it (EXTERNAL_PROPERTY)",
            READ,
            isRead = isRead,
            declared = listOf(value.javaClass),
        )
        return listOf(
            refusedBeside(OfPlainBeside(Plain(Item("s"))), Plain::class.java),
            refusedBeside(OfConstructorBeside(PlainByConstructor(Item("s"))), PlainByConstructor::class.java),
            refusedBeside(OfFunctionBeside(PlainByFunction(Item("s"))), PlainByFunction::class.java),
            // A state's reader passes over the type id, as over any property that it does not know.
            refusedBeside(OfReaderBeside(PlainByReader(Item("s"))), PlainByReader::class.java, isRead = true),
            refusedBeside(OfPropertyReaderBeside(Plain(Item("s"))), Plain::class.java, isRead = true),
            refusedBeside(OfPropertyReaderOfTwo(PlainByTwo(Item("s"))), PlainByTwo::class.java, isRead = true),
        ).flatMap { it.tests() }
    }

    @Test
    fun `a reader of its author's leaves the type id beside a value class to a body that takes no unknown property`() {
        listOf(OfReaderBeside(PlainByReader(Item("s"))), OfPropertyReaderBeside(Plain(Item("s")))).forEach { value ->
            val written = StateJson.mapper.writeValueAsString(value)
            written.assert().isEqualTo("""{"v":{"sku":"s"},"t":"item"}""")
            // As the body of a command and of a request is read.
            val strict = WowJson.mapper.readerFor(value.javaClass)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            assertThrownBy<UnrecognizedPropertyException> { strict.readValue<Any>(written) }
                .hasMessageContaining("Unrecognized property \"t\"")
        }
    }

    private companion object {
        const val NOT_READ = "beside which its type id is not read"
        const val NO_TYPE_ID = "beside which Jackson writes no type id"
        const val BY_CLASS = "by the class alone of what that gives"
        const val OF_ITS_OWN = "is read by one of its own, which Jackson does not write beside it"
        const val WITHOUT_ONE = "it holds without one"
    }
}
