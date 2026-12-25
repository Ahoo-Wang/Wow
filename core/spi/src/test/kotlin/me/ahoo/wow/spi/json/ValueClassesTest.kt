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
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DatabindException
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.exc.InvalidDefinitionException
import tools.jackson.databind.exc.InvalidNullException
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.exc.ValueInstantiationException
import tools.jackson.databind.ser.std.StdSerializer
import tools.jackson.databind.util.StdConverter
import tools.jackson.module.kotlin.jacksonTypeRef
import tools.jackson.module.kotlin.readValue
import java.util.Collections
import java.util.EnumMap
import java.util.LinkedList
import java.util.Optional

/**
 * A value class is written as the value it holds, whole, and reads back as itself (#11049): with the type id and every
 * field of a subtype, wherever the value class is held, whatever it holds. Each row is what Wow's JSON writes of the
 * same shape without the value class. What a value class says of its own JSON (`@JsonValue`, `@JsonCreator`,
 * `@JsonSerialize`, `@JsonDeserialize`) stands, and so does what `null` means for it.
 */
class ValueClassesTest {
    // What the value classes hold: types with a type id in each form, whose subtypes have fields with a default or
    // that may be null, so that a field left out is read back as another value and not refused.

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Payment

    @JsonTypeName("card")
    data class Card(val number: String? = null, val brand: String = "none") : Payment

    @JsonTypeName("cash")
    data class Cash(val amount: Int = 0) : Payment

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    sealed interface Existing {
        val kind: String
    }

    @JsonTypeName("one")
    data class ExistingOne(val n: String? = null) : Existing {
        override val kind: String get() = "one"
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    sealed interface InObject

    @JsonTypeName("one")
    data class InObjectOne(val n: String? = null) : InObject

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    sealed interface InArray

    @JsonTypeName("one")
    data class InArrayOne(val n: String? = null) : InArray

    @JsonTypeInfo(use = JsonTypeInfo.Id.DEDUCTION, defaultImpl = DeducedOne::class)
    sealed interface Deduced
    data class DeducedOne(val a: String? = null) : Deduced
    data class DeducedTwo(val b: String? = null) : Deduced

    data class Item(val sku: String)
    data class Page<T>(val head: T, val rest: List<T>)
    enum class Slot { FIRST }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Outcome<out T>

    @JsonTypeName("ok")
    data class Ok<T>(val value: T) : Outcome<T>

    @JsonTypeName("err")
    data object Err : Outcome<Nothing>

    @JsonTypeName("fail")
    data class Fail(val why: String? = null) : Outcome<Nothing>

    // The value classes.

    @JvmInline
    value class Tender(val payment: Payment)

    @JvmInline
    value class Hidden(private val payment: Payment)

    @JvmInline
    value class Perhaps(val payment: Payment?)

    @JvmInline
    value class Wrapped(val tender: Tender)

    @JvmInline
    value class WrapsPerhaps(val perhaps: Perhaps)

    @JvmInline
    value class WrapsMaybeTender(val tender: Tender?)

    @JvmInline
    value class Bounded<T : Payment>(val value: T)

    @JvmInline
    value class BoundedList<T : Payment>(val values: List<T>)

    @JvmInline
    value class Tagged<T>(val payment: Payment)

    @JvmInline
    value class Values<T>(val values: List<T>)

    @JvmInline
    value class OverValues(val values: Values<Payment>)

    @JvmInline
    value class Payments(val all: List<Payment>)

    @JvmInline
    value class PaymentSet(val all: Set<Payment>)

    @JvmInline
    value class PaymentMap(val all: Map<String, Payment>)

    @JvmInline
    value class PaymentBySlot(val all: Map<Slot, Payment>)

    @JvmInline
    value class PaymentArray(val all: Array<Payment>)

    @JvmInline
    value class PaymentOptional(val payment: Optional<Payment>)

    @JvmInline
    value class PaymentPage(val page: Page<Payment>)

    @JvmInline
    value class PaymentPair(val pair: Pair<Payment, Item>)

    @JvmInline
    value class Items(val all: List<Item>)

    @JvmInline
    value class ItemsByKey(val all: Map<String, List<Item>>)

    @JvmInline
    value class CardOutcome(val outcome: Outcome<Card>)

    @JvmInline
    value class OverExisting(val held: Existing)

    @JvmInline
    value class OverInObject(val held: InObject)

    @JvmInline
    value class OverInArray(val held: InArray)

    @JvmInline
    value class OverDeduced(val held: Deduced)

    // A value class as a subtype.

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Medium

    @JsonTypeName("paper")
    data class Paper(val pages: Int) : Medium

    @JvmInline
    @JsonTypeName("item")
    value class ItemMedium(val item: Item) : Medium

    @JvmInline
    @JsonTypeName("items")
    value class ItemsMedium(val items: List<Item>) : Medium

    @JvmInline
    value class OverMedium(val medium: Medium)

    // Where they are held.

    /**
     * Equal by what its fields hold. No data class: `copy` of one that holds a value class is named otherwise, so the
     * check of the hand-written `equals` ([me.ahoo.wow.spi.SpiValueSemanticsTest]) takes it for one.
     */
    abstract class Holder {
        private fun held(): List<Any?> = javaClass.declaredFields.map { field ->
            field.isAccessible = true
            field.get(this).let { if (it is Array<*>) it.asList() else it }
        }

        override fun equals(other: Any?): Boolean =
            other is Holder && other.javaClass == javaClass && other.held() == held()

        override fun hashCode(): Int = held().hashCode()

        override fun toString(): String = "${javaClass.simpleName}${held()}"
    }

    class OfTender(val v: Tender) : Holder()
    class OfNullable(val v: Tender?) : Holder()
    class OfDefault(val v: Tender = Tender(Card("default"))) : Holder()
    class OfHidden(val v: Hidden) : Holder()
    class OfPerhaps(val v: Perhaps) : Holder()
    class OfNullablePerhaps(val v: Perhaps?) : Holder()
    class OfWrapped(val v: Wrapped) : Holder()
    class OfWrapsPerhaps(val v: WrapsPerhaps) : Holder()
    class OfWrapsMaybeTender(val v: WrapsMaybeTender) : Holder()
    class OfBounded(val v: Bounded<Payment>) : Holder()
    class OfBoundedCard(val v: Bounded<Card>) : Holder()
    class OfBoundedList(val v: BoundedList<Payment>) : Holder()
    class OfTagged(val v: Tagged<String>) : Holder()
    class OfOverValues(val v: OverValues) : Holder()
    class OfList(val v: List<Tender>) : Holder()
    class OfNullableElements(val v: List<Tender?>) : Holder()
    class OfSet(val v: Set<Tender>) : Holder()
    class OfMap(val v: Map<String, Tender>) : Holder()
    class OfNested(val v: Map<String, List<Tender>>) : Holder()
    class OfOptional(val v: Optional<Tender>) : Holder()
    class OfPage(val v: Page<Tender>) : Holder()
    class OfWrappedList(val v: List<Wrapped>) : Holder()
    class OfPerhapsList(val v: List<Perhaps>) : Holder()
    class OfNullablePerhapsList(val v: List<Perhaps?>) : Holder()
    class OfBoundedElements(val v: List<Bounded<Card>>) : Holder()
    class OfPayments(val v: Payments) : Holder()
    class OfPaymentsList(val v: List<Payments>) : Holder()
    class OfPaymentSet(val v: PaymentSet) : Holder()
    class OfPaymentMap(val v: PaymentMap) : Holder()
    class OfPaymentBySlot(val v: PaymentBySlot) : Holder()
    class OfPaymentOptional(val v: PaymentOptional) : Holder()
    class OfPaymentPage(val v: PaymentPage) : Holder()
    class OfPaymentPair(val v: PaymentPair) : Holder()
    class OfItems(val v: Items) : Holder()
    class OfNullableItems(val v: Items?) : Holder()
    class OfItemsList(val v: List<Items>) : Holder()
    class OfItemsByKey(val v: ItemsByKey) : Holder()
    class OfOutcome(val v: CardOutcome) : Holder()
    class OfOutcomes(val v: List<CardOutcome>) : Holder()
    class OfExisting(val v: OverExisting, val l: List<OverExisting>) : Holder()
    class OfInObject(val v: OverInObject, val l: List<OverInObject>) : Holder()
    class OfInArray(val v: OverInArray, val l: List<OverInArray>) : Holder()
    class OfDeduced(val v: OverDeduced, val l: List<OverDeduced>) : Holder()
    class OfMedium(val v: Medium) : Holder()
    class OfMediums(val v: List<Medium>) : Holder()
    class OfMediumMap(val v: Map<String, Medium>) : Holder()
    class OfMediumOptional(val v: Optional<Medium>) : Holder()
    class OfOverMedium(val v: OverMedium) : Holder()

    class OfPresent(
        @get:JsonInclude(JsonInclude.Include.NON_EMPTY) val list: Payments = Payments(emptyList()),
        @get:JsonInclude(JsonInclude.Include.NON_NULL) val one: Tender? = null,
    ) : Holder()

    /** Assigned in its body, as a state's property is. */
    class OfBody : Holder() {
        var v: Tender = Tender(Cash())
    }

    /** The same of a generic one, whose setter keeps the argument that a constructor's parameter would not. */
    class OfBodyValues : Holder() {
        var v: Values<Item> = Values(emptyList())
        var maybe: Values<Item>? = null
    }

    /** Written and not read. */
    class OfComputed(val number: String) {
        val v: Tender get() = Tender(Card(number))
        val all: List<Tender> get() = listOf(v)
    }

    class OfArray(val v: Array<Tender>) : Holder()
    class OfPaymentArray(val v: PaymentArray) : Holder()

    /** A [value] of [type], and the [json] it is written as. */
    private class Trip(val name: String, val value: Any, val type: JavaType, val json: String)

    private inline fun <reified T : Any> trip(name: String, value: T, json: String) =
        Trip(name, value, mapper.constructType(jacksonTypeRef<T>().type), json)

    private val card = Card("4111", "visa")
    private val cardJson = """{"type":"card","number":"4111","brand":"visa"}"""
    private val tender = Tender(card)

    private fun tests(trips: List<Trip>): List<DynamicTest> = trips.map { trip ->
        DynamicTest.dynamicTest(trip.name) {
            val written = mapper.writeValueAsString(trip.value)
            // Read first: a value that comes back as another one, with no failure, is the defect.
            mapper.readValue<Any>(written, trip.type).assert().describedAs("read back from $written")
                .isEqualTo(trip.value)
            mapper.readTree(written).assert().isEqualTo(mapper.readTree(trip.json))
        }
    }

    @TestFactory
    fun `a value class over a polymorphic value keeps the fields of its subtype, wherever it is held`() = tests(
        listOf(
            trip("a property", OfTender(tender), """{"v":$cardJson}"""),
            trip("a nullable property", OfNullable(tender), """{"v":$cardJson}"""),
            trip("a property with a default", OfDefault(tender), """{"v":$cardJson}"""),
            trip("a property of the body", OfBody().also { it.v = tender }, """{"v":$cardJson}"""),
            trip("its own property private", OfHidden(Hidden(card)), """{"v":$cardJson}"""),
            trip("over a nullable value", OfPerhaps(Perhaps(card)), """{"v":$cardJson}"""),
            trip("over a nullable value, nullable itself", OfNullablePerhaps(Perhaps(card)), """{"v":$cardJson}"""),
            trip("over a value class", OfWrapped(Wrapped(tender)), """{"v":$cardJson}"""),
            trip(
                "over a value class over a nullable value",
                OfWrapsPerhaps(WrapsPerhaps(Perhaps(card))),
                """{"v":$cardJson}""",
            ),
            trip(
                "over a nullable value class",
                OfWrapsMaybeTender(WrapsMaybeTender(tender)),
                """{"v":$cardJson}""",
            ),
            trip("a list's element", OfList(listOf(tender)), """{"v":[$cardJson]}"""),
            trip("a list's nullable element", OfNullableElements(listOf(tender, null)), """{"v":[$cardJson,null]}"""),
            trip("a set's element", OfSet(setOf(tender)), """{"v":[$cardJson]}"""),
            trip("an array's element", OfArray(arrayOf(tender)), """{"v":[$cardJson]}"""),
            trip("a map's value", OfMap(mapOf("a" to tender)), """{"v":{"a":$cardJson}}"""),
            trip("nested containers", OfNested(mapOf("a" to listOf(tender))), """{"v":{"a":[$cardJson]}}"""),
            trip("an Optional's value", OfOptional(Optional.of(tender)), """{"v":$cardJson}"""),
            trip(
                "a type argument",
                OfPage(Page(tender, listOf(tender))),
                """{"v":{"head":$cardJson,"rest":[$cardJson]}}""",
            ),
            trip("a value class over it in a list", OfWrappedList(listOf(Wrapped(tender))), """{"v":[$cardJson]}"""),
            trip("the value itself", tender, cardJson),
            trip("a list itself", listOf(tender), "[$cardJson]"),
            trip(
                "left out when empty or null, here neither",
                OfPresent(Payments(listOf(card)), tender),
                """{"list":[$cardJson],"one":$cardJson}""",
            ),
        ),
    )

    @TestFactory
    fun `a generic value class keeps the fields its bound or its own property types`() = tests(
        listOf(
            trip("bounded by the type", OfBounded(Bounded(card)), """{"v":$cardJson}"""),
            trip("bounded, of a subtype", OfBoundedCard(Bounded(card)), """{"v":$cardJson}"""),
            trip("a list of its bounded parameter", OfBoundedList(BoundedList(listOf(card))), """{"v":[$cardJson]}"""),
            trip("bounded, a list's element", OfBoundedElements(listOf(Bounded(card))), """{"v":[$cardJson]}"""),
            trip(
                "assigned in a class's body",
                OfBodyValues().also {
                    it.v = Values(listOf(Item("s")))
                    it.maybe = it.v
                },
                """{"v":[{"sku":"s"}],"maybe":[{"sku":"s"}]}""",
            ),
            trip("a parameter its value does not use", OfTagged(Tagged(card)), """{"v":$cardJson}"""),
            trip(
                "of a named argument, in a value class",
                OfOverValues(OverValues(Values(listOf(card)))),
                """{"v":[$cardJson]}""",
            ),
        ),
    )

    @TestFactory
    fun `each form of a type id is written with the value's fields`() = tests(
        listOf(
            trip(
                "EXISTING_PROPERTY",
                OfExisting(OverExisting(ExistingOne("x")), listOf(OverExisting(ExistingOne("x")))),
                """{"v":{"kind":"one","n":"x"},"l":[{"kind":"one","n":"x"}]}""",
            ),
            trip(
                "WRAPPER_OBJECT",
                OfInObject(OverInObject(InObjectOne("x")), listOf(OverInObject(InObjectOne("x")))),
                """{"v":{"one":{"n":"x"}},"l":[{"one":{"n":"x"}}]}""",
            ),
            trip(
                "WRAPPER_ARRAY",
                OfInArray(OverInArray(InArrayOne("x")), listOf(OverInArray(InArrayOne("x")))),
                """{"v":["one",{"n":"x"}],"l":[["one",{"n":"x"}]]}""",
            ),
            trip(
                "DEDUCTION",
                OfDeduced(OverDeduced(DeducedTwo("x")), listOf(OverDeduced(DeducedTwo("x")))),
                """{"v":{"b":"x"},"l":[{"b":"x"}]}""",
            ),
        ),
    )

    @TestFactory
    fun `a value class over a container keeps the types of what it contains`() = tests(
        listOf(
            trip(
                "List",
                OfPayments(Payments(listOf(card, Cash(3)))),
                """{"v":[$cardJson,{"type":"cash","amount":3}]}""",
            ),
            trip("a singleton list", OfPayments(Payments(Collections.singletonList(card))), """{"v":[$cardJson]}"""),
            trip("a linked list", OfPayments(Payments(LinkedList(listOf(card)))), """{"v":[$cardJson]}"""),
            trip("List, a list's element", OfPaymentsList(listOf(Payments(listOf(card)))), """{"v":[[$cardJson]]}"""),
            trip("Set", OfPaymentSet(PaymentSet(setOf(card))), """{"v":[$cardJson]}"""),
            trip("Map", OfPaymentMap(PaymentMap(mapOf("a" to card))), """{"v":{"a":$cardJson}}"""),
            trip(
                "EnumMap",
                OfPaymentBySlot(PaymentBySlot(EnumMap(mapOf(Slot.FIRST to card)))),
                """{"v":{"FIRST":$cardJson}}""",
            ),
            trip("Optional", OfPaymentOptional(PaymentOptional(Optional.of(card))), """{"v":$cardJson}"""),
            trip(
                "a generic class",
                OfPaymentPage(PaymentPage(Page(card, listOf(card)))),
                """{"v":{"head":$cardJson,"rest":[$cardJson]}}""",
            ),
            trip(
                "Pair",
                OfPaymentPair(PaymentPair(card to Item("s"))),
                """{"v":{"first":$cardJson,"second":{"sku":"s"}}}""",
            ),
            trip("a list of a plain class", OfItems(Items(listOf(Item("s")))), """{"v":[{"sku":"s"}]}"""),
            trip("the same, nullable", OfNullableItems(Items(listOf(Item("s")))), """{"v":[{"sku":"s"}]}"""),
            trip(
                "the same, a list's element",
                OfItemsList(listOf(Items(listOf(Item("s"))))),
                """{"v":[[{"sku":"s"}]]}""",
            ),
            trip(
                "a map of lists of a plain class",
                OfItemsByKey(ItemsByKey(mapOf("a" to listOf(Item("s"))))),
                """{"v":{"a":[{"sku":"s"}]}}""",
            ),
            trip(
                "a generic outcome's value",
                OfOutcome(CardOutcome(Ok(card))),
                """{"v":{"type":"ok","value":$cardJson}}""",
            ),
            trip(
                "a generic outcome's failure",
                OfOutcome(CardOutcome(Fail("w"))),
                """{"v":{"type":"fail","why":"w"}}""",
            ),
            trip(
                "generic outcomes in a list, one of no argument",
                OfOutcomes(listOf(CardOutcome(Ok(card)), CardOutcome(Err))),
                """{"v":[{"type":"ok","value":$cardJson},{"type":"err"}]}""",
            ),
        ),
    )

    @TestFactory
    fun `a value class that is a subtype is written under its own type id`(): List<DynamicTest> {
        val item = ItemMedium(Item("s"))
        val json = """{"kind":"item","sku":"s"}"""
        return tests(
            listOf(
                trip("a property", OfMedium(item), """{"v":$json}"""),
                trip(
                    "a list's element, beside a plain subtype",
                    OfMediums(listOf(item, Paper(3))),
                    """{"v":[$json,{"kind":"paper","pages":3}]}""",
                ),
                trip("a map's value", OfMediumMap(mapOf("a" to item)), """{"v":{"a":$json}}"""),
                trip("an Optional's value", OfMediumOptional(Optional.of(item)), """{"v":$json}"""),
                trip("the value itself", item as Medium, json),
                trip("over a list", OfMedium(ItemsMedium(listOf(Item("s")))), """{"v":["items",[{"sku":"s"}]]}"""),
                trip("held by a value class", OfOverMedium(OverMedium(item)), """{"v":$json}"""),
            ),
        )
    }

    @Test
    fun `a computed property is written whole`() {
        mapper.readTree(mapper.writeValueAsString(OfComputed("4111"))).assert().isEqualTo(
            mapper.readTree(
                """{"number":"4111","v":{"type":"card","number":"4111","brand":"none"},""" +
                    """"all":[{"type":"card","number":"4111","brand":"none"}]}""",
            ),
        )
    }

    /** The mappers that write a state, a command's body and a caller's JSON share [WowJson.builder]'s configuration. */
    @Test
    fun `each mapper of Wow writes it whole`() {
        val body = OfList(listOf(tender))
        val expected = mapper.readTree("""{"v":[$cardJson]}""")
        mapOf(
            "WowJson" to WowJson.mapper.valueToTree(body),
            "WowJson.builder" to WowJson.builder().build().valueToTree(body),
            "StateJson" to StateJson.mapper.valueToTree(body),
            "CommandBodyJson" to CommandBodyJson.tree(body),
        ).forEach { (name, written) -> written.assert().describedAs(name).isEqualTo(expected) }
        WowJson.readerBuilder().build().readValue<OfList>(expected.toString()).assert().isEqualTo(body)
    }

    /** What held before the fix as well, and is to hold after it: an array keeps its elements' type. */
    @TestFactory
    fun `an empty value, and an array of polymorphic values, read back as themselves`() = tests(
        listOf(
            trip("an empty list", OfPayments(Payments(emptyList())), """{"v":[]}"""),
            trip("an empty map", OfPaymentMap(PaymentMap(emptyMap())), """{"v":{}}"""),
            trip("an outcome of no field", OfOutcome(CardOutcome(Err)), """{"v":{"type":"err"}}"""),
            trip("left out when empty and null", OfPresent(), "{}"),
            trip("Array", OfPaymentArray(PaymentArray(arrayOf(card))), """{"v":[$cardJson]}"""),
        ),
    )

    @Test
    fun `null is what the property that holds the value class says of it`() {
        // Not nullable, over a value that is not: refused, as a plain property is.
        listOf("""{"v":null}""", "{}").forEach { json ->
            assertThrows<MismatchedInputException> { mapper.readValue<OfTender>(json) }
        }
        assertThrows<InvalidNullException> { mapper.readValue<OfList>("""{"v":[null]}""") }
        // Nullable: no value class at all.
        mapper.readValue<OfNullable>("""{"v":null}""").assert().isEqualTo(OfNullable(null))
        mapper.readValue<OfNullableElements>("""{"v":[null]}""").assert().isEqualTo(OfNullableElements(listOf(null)))
        mapper.readValue<OfNullablePerhaps>("""{"v":null}""").assert().isEqualTo(OfNullablePerhaps(null))
        mapper.readValue<OfNullablePerhapsList>("""{"v":[null]}""").assert()
            .isEqualTo(OfNullablePerhapsList(listOf(null)))
        // Not nullable, over a nullable value: the value class of null, and refused when missing.
        mapper.writeValueAsString(OfPerhaps(Perhaps(null))).assert().isEqualTo("""{"v":null}""")
        mapper.readValue<OfPerhaps>("""{"v":null}""").assert().isEqualTo(OfPerhaps(Perhaps(null)))
        assertThrows<MismatchedInputException> { mapper.readValue<OfPerhaps>("{}") }
        mapper.readValue<OfWrapsMaybeTender>("""{"v":null}""").assert()
            .isEqualTo(OfWrapsMaybeTender(WrapsMaybeTender(null)))
        // An element of a list does not say so: refused, never another value.
        assertThrows<InvalidNullException> { mapper.readValue<OfPerhapsList>("""{"v":[null]}""") }
        // A default stands for a value that is missing.
        mapper.readValue<OfDefault>("{}").assert().isEqualTo(OfDefault())
    }

    // A type id that a property gives, of a type that has none of its own.

    sealed interface Bare
    data class BareOne(val n: String? = null) : Bare

    @JvmInline
    value class BareItem(val item: Item) : Bare

    @JvmInline
    value class OverBare(val bare: Bare)

    @JvmInline
    value class OverBares(val all: List<Bare>)

    @JvmInline
    value class OverBareMap(val all: Map<String, Bare>)

    @JvmInline
    value class OverBareOptional(val bare: Optional<Bare>)

    @JvmInline
    value class OverPages(val all: Array<Page<Payment>>)

    @Target(AnnotationTarget.PROPERTY_GETTER)
    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.SIMPLE_NAME, property = "t")
    annotation class Typed

    class OfOverBare(@get:Typed val v: OverBare) : Holder()
    class OfOverBareList(@get:Typed val v: List<OverBare>) : Holder()
    class OfOverBareByName(@get:Typed val v: Map<String, OverBare>) : Holder()
    class OfOverBares(@get:Typed val v: OverBares) : Holder()
    class OfOverBaresList(@get:Typed val v: List<OverBares>) : Holder()
    class OfOverBareMap(@get:Typed val v: OverBareMap) : Holder()
    class OfOverBareOptional(@get:Typed val v: OverBareOptional) : Holder()
    class OfBare(@get:Typed val v: Bare, @get:Typed val l: List<Bare>) : Holder()
    class OfPages(val v: OverPages) : Holder()

    @TestFactory
    fun `a type id that a property gives names what the value class holds, or the value class that is a subtype`() =
        tests(
            listOf(
                trip("over the value", OfOverBare(OverBare(BareOne("x"))), """{"v":$BARE}"""),
                trip("in a list", OfOverBareList(listOf(OverBare(BareOne("x")))), """{"v":[$BARE]}"""),
                trip("in a map", OfOverBareByName(mapOf("a" to OverBare(BareOne("x")))), """{"v":{"a":$BARE}}"""),
                trip("over a list", OfOverBares(OverBares(listOf(BareOne("x")))), """{"v":[$BARE]}"""),
                trip(
                    "over a list, in a list",
                    OfOverBaresList(listOf(OverBares(listOf(BareOne("x"))))),
                    """{"v":[[$BARE]]}""",
                ),
                trip("over a map", OfOverBareMap(OverBareMap(mapOf("a" to BareOne("x")))), """{"v":{"a":$BARE}}"""),
                trip(
                    "over an Optional",
                    OfOverBareOptional(OverBareOptional(Optional.of(BareOne("x")))),
                    """{"v":$BARE}""",
                ),
                trip(
                    "a value class that is a subtype",
                    OfBare(BareItem(Item("s")), listOf(BareItem(Item("s")), BareOne("x"))),
                    """{"v":{"t":"BareItem","sku":"s"},"l":[{"t":"BareItem","sku":"s"},$BARE]}""",
                ),
            ),
        )

    // A value class that holds itself, and one within what it holds.

    @JvmInline
    value class Nested(val all: List<Nested>)

    @JvmInline
    value class NestedByName(val all: Map<String, NestedByName>)

    @JvmInline
    value class Branches(val all: List<Branch>)

    data class Branch(val name: String, val branches: List<Branches>)

    class OfNestedItself(val v: Nested) : Holder()
    class OfNestedByName(val v: NestedByName) : Holder()
    class OfBranches(val v: Branches) : Holder()

    @TestFactory
    fun `a value class that holds others of itself reads back`() = tests(
        listOf(
            trip("in a list", OfNestedItself(Nested(listOf(Nested(emptyList())))), """{"v":[[]]}"""),
            trip(
                "in a map",
                OfNestedByName(NestedByName(mapOf("a" to NestedByName(emptyMap())))),
                """{"v":{"a":{}}}""",
            ),
            trip(
                "through a class",
                OfBranches(Branches(listOf(Branch("a", listOf(Branches(listOf(Branch("b", emptyList())))))))),
                """{"v":[{"name":"a","branches":[[{"name":"b","branches":[]}]]}]}""",
            ),
            trip(
                "an array of a generic class",
                OfPages(OverPages(arrayOf(Page(card, listOf(card))))),
                """{"v":[{"head":$cardJson,"rest":[$cardJson]}]}""",
            ),
        ),
    )

    class OfNotEmpty(
        @get:JsonInclude(JsonInclude.Include.NON_EMPTY) val v: Perhaps? = null,
        @get:JsonInclude(JsonInclude.Include.NON_EMPTY) val l: List<Payments>? = null,
    ) : Holder()

    @Test
    fun `a value class is empty where what it holds is`() {
        mapper.writeValueAsString(OfNotEmpty(Perhaps(null))).assert().isEqualTo("{}")
        mapper.writeValueAsString(OfNotEmpty(l = listOf(Payments(emptyList())))).assert().isEqualTo("""{"l":[[]]}""")
        mapper.readTree(mapper.writeValueAsString(OfNotEmpty(Perhaps(card)))).assert()
            .isEqualTo(mapper.readTree("""{"v":$cardJson}"""))
    }

    // What JSON's one null does not tell apart, as the reference page lists it.

    @JvmInline
    value class Box<T>(val value: T)

    @JvmInline
    value class OuterOfMaybe(val inner: Perhaps?)

    class OfOptionalPerhaps(val v: Optional<Perhaps>) : Holder()
    class OfNullableBox(val v: Box<String?>?) : Holder()
    class OfTextBox(val v: Box<String?>) : Holder()
    class OfOuterOfMaybe(val v: OuterOfMaybe) : Holder()

    @Test
    fun `a value class of null reads back as the null of what holds it`() {
        val none = Perhaps(null)
        fun readBack(written: Any): Any = mapper.readValue(mapper.writeValueAsString(written), written.javaClass)
        readBack(OfNullablePerhaps(none)).assert().isEqualTo(OfNullablePerhaps(null))
        readBack(OfNullableBox(Box(null))).assert().isEqualTo(OfNullableBox(null))
        readBack(OfOptionalPerhaps(Optional.of(none))).assert().isEqualTo(OfOptionalPerhaps(Optional.empty()))
        readBack(OfOuterOfMaybe(OuterOfMaybe(none))).assert().isEqualTo(OfOuterOfMaybe(OuterOfMaybe(null)))
        // Not nullable, and a property: the one that keeps it.
        readBack(OfPerhaps(none)).assert().isEqualTo(OfPerhaps(none))
    }

    @TestFactory
    fun `a null or an empty Optional within a value class is refused where nothing says that it may be one`() = listOf(
        "a value class over one that is not nullable" to OfWrapsPerhaps(WrapsPerhaps(Perhaps(null))),
        "a list's element" to OfPerhapsList(listOf(Perhaps(null))),
        "a generic one" to OfTextBox(Box(null)),
        "an empty Optional" to OfPaymentOptional(PaymentOptional(Optional.empty())),
    ).map { (name, value) ->
        DynamicTest.dynamicTest(name) {
            val written = mapper.writeValueAsString(value)
            assertThrows<DatabindException>("read back from $written") { mapper.readValue(written, value.javaClass) }
        }
    }

    // Value classes that say what their JSON is.

    @JvmInline
    value class ByFunction(val payment: Payment) {
        @JsonValue
        fun json(): String = "card:" + (payment as Card).number

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: String): ByFunction = ByFunction(Card(json.removePrefix("card:"), "visa"))
        }
    }

    /** The same over a class with no type id. */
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

    @JvmInline
    value class ByDisabledFunction(val payment: Payment) {
        @JsonValue(false)
        fun json(): String = "not this: $payment"
    }

    @JvmInline
    value class ByGetter(@get:JsonValue val payment: Payment)

    @JvmInline
    value class ByCreator(val payments: List<Payment>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(payments: List<Payment>): ByCreator = ByCreator(payments.reversed())
        }
    }

    /** Read from an object of two values, which is no one value that it holds. */
    @JvmInline
    value class ByParts(val payment: Payment) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(
                @JsonProperty("number") number: String,
                @JsonProperty("brand") brand: String,
            ): ByParts = ByParts(Card(number, brand))
        }
    }

    @JvmInline
    value class ByDisabledCreator(val payments: List<Payment>) {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DISABLED)
            fun of(payments: List<Payment>): ByDisabledCreator = ByDisabledCreator(payments.reversed())
        }
    }

    class NumberWriter : StdSerializer<BySerializer>(BySerializer::class.java) {
        override fun serialize(value: BySerializer, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString((value.payment as Card).number)
        }
    }

    class NumberReader : StdDeserializer<BySerializer>(BySerializer::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): BySerializer =
            BySerializer(Card(p.string, "visa"))
    }

    @JvmInline
    @JsonSerialize(using = NumberWriter::class)
    @JsonDeserialize(using = NumberReader::class)
    value class BySerializer(val payment: Payment)

    class ToNumber : StdConverter<ByConverter, String>() {
        override fun convert(value: ByConverter): String = (value.payment as Card).number.orEmpty()
    }

    class OfNumber : StdConverter<String, ByConverter>() {
        override fun convert(value: String): ByConverter = ByConverter(Card(value, "visa"))
    }

    @JvmInline
    @JsonSerialize(converter = ToNumber::class)
    @JsonDeserialize(converter = OfNumber::class)
    value class ByConverter(val payment: Payment)

    class TenderWriter : StdSerializer<Tender>(Tender::class.java) {
        override fun serialize(value: Tender, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString((value.payment as Card).number)
        }
    }

    class TenderReader : StdDeserializer<Tender>(Tender::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Tender = Tender(Card(p.string, "visa"))
    }

    class OfTenderBySerializer(
        @get:JsonSerialize(contentUsing = TenderWriter::class)
        @field:JsonDeserialize(contentUsing = TenderReader::class)
        val l: List<Tender>,
    ) : Holder()

    class OfByFunctionList(val l: List<ByFunction>) : Holder()
    class OfItemByFunction(val v: ItemByFunction, val l: List<ItemByFunction>) : Holder()
    class OfByDisabledFunction(val v: ByDisabledFunction, val l: List<ByDisabledFunction>) : Holder()
    class OfByGetter(val v: ByGetter, val l: List<ByGetter>) : Holder()
    class OfByCreator(val v: ByCreator) : Holder()
    class OfByParts(val v: ByParts) : Holder()
    class OfByDisabledCreator(val v: ByDisabledCreator) : Holder()
    class OfBySerializerList(val l: List<BySerializer>) : Holder()
    class OfByConverterList(val l: List<ByConverter>) : Holder()

    @TestFactory
    fun `a value class's own JSON stands`() = tests(
        listOf(
            trip(
                "a @JsonValue function and its creator",
                OfByFunctionList(listOf(ByFunction(card))),
                """{"l":["card:4111"]}""",
            ),
            trip(
                "the same over a class with no type id",
                OfItemByFunction(ItemByFunction(Item("s")), listOf(ItemByFunction(Item("s")))),
                """{"v":"sku:s","l":["sku:s"]}""",
            ),
            trip(
                "@JsonSerialize and @JsonDeserialize",
                OfBySerializerList(listOf(BySerializer(card))),
                """{"l":["4111"]}""",
            ),
            trip("a converter", OfByConverterList(listOf(ByConverter(card))), """{"l":["4111"]}"""),
            trip("a property's own serializer", OfTenderBySerializer(listOf(tender)), """{"l":["4111"]}"""),
        ),
    )

    @TestFactory
    fun `a mark that says nothing else leaves it the value it holds`() = tests(
        listOf(
            trip(
                "@JsonValue(false)",
                OfByDisabledFunction(ByDisabledFunction(card), listOf(ByDisabledFunction(card))),
                """{"v":$cardJson,"l":[$cardJson]}""",
            ),
            trip(
                "@JsonValue on the property it holds",
                OfByGetter(ByGetter(card), listOf(ByGetter(card))),
                """{"v":$cardJson,"l":[$cardJson]}""",
            ),
            trip(
                "a creator marked DISABLED",
                OfByDisabledCreator(ByDisabledCreator(listOf(card, Cash(3)))),
                """{"v":[$cardJson,{"type":"cash","amount":3}]}""",
            ),
        ),
    )

    @Test
    fun `a @JsonCreator makes the value class of the type its parameter names`() {
        // It reverses what it is given, so that a value made without it is told.
        mapper.readValue<OfByCreator>("""{"v":[$cardJson,{"type":"cash","amount":3}]}""").assert()
            .isEqualTo(OfByCreator(ByCreator(listOf(Cash(3), card))))
    }

    /** The Kotlin module's answer, which stands: the build refuses the class, whose value never reads back. */
    @Test
    fun `a @JsonCreator of two values is refused, saying so`() {
        val written = mapper.writeValueAsString(OfByParts(ByParts(card)))
        written.assert().isEqualTo("""{"v":$cardJson}""")
        assertThrows<InvalidDefinitionException> { mapper.readValue<OfByParts>(written) }
            .message.orEmpty().assert().contains("argument size of a Creator")
    }

    // A value class that checks what it holds.

    @JvmInline
    value class Checked(val payment: Payment) {
        init {
            require((payment as Card).number != "bad") { "a bad number" }
        }
    }

    class OfChecked(val v: Checked) : Holder()
    class OfCheckedList(val v: List<Checked>) : Holder()

    /** It holds the payment itself, as the JVM has it, so nothing makes a [Checked] when one is read. */
    @JvmInline
    value class OverChecked(val checked: Checked)

    class OfOverChecked(val v: OverChecked) : Holder()

    @Test
    fun `what a value class requires is asked of the value read, and refused as JSON that does not read`() {
        val good = Checked(card)
        mapper.readValue<OfChecked>("""{"v":$cardJson}""").assert().isEqualTo(OfChecked(good))
        val bad = """{"type":"card","number":"bad"}"""
        assertThrows<DatabindException> { mapper.readValue<OfChecked>("""{"v":$bad}""") }
            .message.orEmpty().assert().contains("a bad number")
        assertThrows<DatabindException> { mapper.readValue<OfCheckedList>("""{"v":[$bad]}""") }
            .message.orEmpty().assert().contains("a bad number")
        // Read as the value of another value class, it is not made, so its check is not asked.
        mapper.readValue<OfOverChecked>("""{"v":$bad}""").v.checked.payment.assert().isEqualTo(Card("bad"))
        // Read as itself: never the `IllegalArgumentException` of its own check.
        assertThrows<ValueInstantiationException> { mapper.readValue<Checked>(bad) }
            .message.orEmpty().assert().contains("a bad number")
    }

    private companion object {
        val mapper = WowJson.mapper
        const val BARE = """{"t":"BareOne","n":"x"}"""
    }
}
