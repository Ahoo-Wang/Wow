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

import com.fasterxml.jackson.annotation.JsonMerge
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.ValueClassPayloads.ANY_OBJECT
import me.ahoo.wow.manifest.tools.ValueClassPayloads.NOT_OVERRIDABLE
import me.ahoo.wow.manifest.tools.ValueClassPayloads.outcomeOf
import me.ahoo.wow.manifest.tools.ValueClassPayloads.requireReadBack
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.Optional
import java.util.UUID

/**
 * A generic value class whose type argument the JVM does not keep (#11049): a property of it is held as what the value
 * class holds, erased, so nothing at run time says that the `Box<Card>` is of a card. Wow's JSON writes the argument
 * with no type id and reads it back as a map, which no serializer can mend. The Manifest's generation refuses such a
 * property wherever a command, an event, a state, a route's request or its response reaches its class, and no schema
 * override lets it through, since an override describes what is written and does not change what is read.
 *
 * What the JVM does keep builds, and reads back as itself: a boxed one, a list's type argument by a setter or a field,
 * a bound that types the value, a parameter the value does not use, and arguments JSON itself tells apart.
 */
class ErasedValueClassesTest {
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Payment

    @JsonTypeName("card")
    data class Card(val number: String? = null) : Payment

    data class Item(val sku: String)

    @JvmInline
    value class Box<T>(val value: T)

    @JvmInline
    value class Values<T>(val values: List<T>)

    @JvmInline
    value class ByKey<T>(val values: Map<String, T>)

    @JvmInline
    value class Maybe<T>(val value: Optional<T>)

    /** Its value is of its second parameter. */
    @JvmInline
    value class Second<A, B>(val value: List<B>)

    @JvmInline
    value class OverBox(val box: Box<Item>)

    @JvmInline
    value class OverValues(val values: Values<Payment>)

    @JvmInline
    value class Bounded<T : Payment>(val value: T)

    /** Its bound has subclasses that no type id tells apart. */
    @JvmInline
    value class BoundBase<T : Base>(val value: T)

    open class Base(val a: String)

    class Sub(a: String, val b: String) : Base(a)

    @JvmInline
    value class BoundNumber<T : Number>(val value: T)

    @JvmInline
    value class BoundText<T : CharSequence>(val value: T)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Outcome<out T>

    @JsonTypeName("ok")
    data class Ok<T>(val value: T) : Outcome<T>

    @JvmInline
    value class BoundOutcome<T : Outcome<*>>(val value: T)

    @JvmInline
    value class Keyed<K>(val counts: Map<K, Int>)

    @JvmInline
    value class Code(val text: String)

    enum class Kind { ONE }

    /** Its value does not use its parameter. */
    @JvmInline
    value class Tagged<T>(val payment: Payment)

    @JvmInline
    value class Tender(val payment: Payment)

    /** It holds the value class of a type parameter of its own. */
    data class Page<T>(val v: Box<T>)

    data class PageOfValues<T>(val v: Values<T>)

    // What the generation refuses.
    data class OfBox(val v: Box<Item>)
    data class OfPolymorphicBox(val v: Box<Payment>)
    data class OfListInBox(val v: Box<List<Item>>)
    data class OfBoxInBox(val v: Box<Box<Item>>)
    data class OfValues(val v: Values<Item>)
    data class OfPolymorphicValues(val v: Values<Payment>)
    data class OfNullableValues(val v: Values<Item>?)
    data class OfByKey(val v: ByKey<Item>)
    data class OfMaybe(val v: Maybe<Item>)
    data class OfSecond(val v: Second<Int, Item>)
    data class OfOverBox(val v: OverBox)

    /** Kotlin's signature of a nullable one names what the argument, a value class, holds. */
    data class OfNullableBoxOfTender(val v: Box<Tender>?)

    /** Assigned in its body, by a setter of an `Object`. */
    class OfAssignedBox {
        var v: Box<Item> = Box(Item("none"))
    }

    /** Its setter keeps the argument, by which it is read; what writes it does not, and leaves out the type id. */
    class OfAssignedPayments {
        var v: Values<Payment> = Values(emptyList())
    }

    /** Arguments of the platform's, of Kotlin's and of the application's that JSON does not tell from another. */
    data class OfLong(val v: Box<Long>)
    data class OfShort(val v: Box<Short>)
    data class OfByte(val v: Box<Byte>)
    data class OfFloat(val v: Box<Float>)
    data class OfDouble(val v: Box<Double>)
    data class OfChar(val v: Box<Char>)
    data class OfBigInteger(val v: Box<BigInteger>)
    data class OfBigDecimal(val v: Box<BigDecimal>)
    data class OfUuid(val v: Box<UUID>)
    data class OfInstant(val v: Box<Instant>)
    data class OfDate(val v: Box<LocalDate>)
    data class OfDuration(val v: Box<Duration>)
    data class OfKind(val v: Box<Kind>)
    data class OfTree(val v: Box<JsonNode>)
    data class OfArray(val v: Box<Array<String>>)
    data class OfInts(val v: Box<IntArray>)
    data class OfSet(val v: Box<Set<String>>)
    data class OfLongs(val v: Values<Long>)
    data class OfListOfLongs(val v: Box<List<Long>>)
    data class OfMapOfUuids(val v: Box<Map<String, UUID>>)
    data class OfMapByInt(val v: Box<Map<Int, String>>)
    data class OfKeyedByInt(val v: Keyed<Int>)
    data class OfCode(val v: Box<Code>)
    data class OfStarInBox(val v: Box<Box<*>>)

    /** Narrower than a bound that no type id tells it from. */
    data class OfNarrowBound(val v: BoundBase<Sub>)
    data class OfNarrowNumber(val v: BoundNumber<Long>)

    /** Of a bound that is polymorphic, an argument whose own the JVM does not keep. */
    data class OfOutcome(val v: BoundOutcome<Ok<Item>>)

    data class OfPage(val page: Page<Item>)

    /** Its parameter is bound by a class that extends the holder. */
    abstract class Paged<T> {
        abstract val v: Box<T>
    }
    data class OfPaged(override val v: Box<Item>) : Paged<Item>()

    /** Taken by a constructor and held as another property. */
    class OfParameter(v: Values<Item>) {
        val all: List<Item> = v.values
    }
    data class OfPageOfValues(val page: PageOfValues<Item>)

    // What it does not.

    /** Assigned in its body, as a state's property is: by a setter, or a field, of a `List<Item>`. */
    class OfAssigned {
        var v: Values<Item> = Values(emptyList())
        var maybe: Values<Item>? = null
        var own: Values<Item> = Values(emptyList())
            private set
        var longs: Values<Long> = Values(emptyList())

        fun with(items: Values<Item>): OfAssigned = apply {
            v = items
            maybe = items
            own = items
            longs = Values(listOf(1))
        }
    }

    /** Read into the list its getter gives, which keeps the argument as well. */
    class OfMerged {
        private val held = mutableListOf<Item>()

        @get:JsonMerge
        val v: Values<Item> get() = Values(held)

        fun with(item: Item): OfMerged = apply { held += item }
    }

    data class OfNullableBox(val v: Box<Payment>?)
    data class OfBoxes(val v: List<Box<Payment>>)
    data class OfBounded(val v: Bounded<Payment>)
    data class OfTagged(val v: Tagged<Item>)
    data class OfOverValues(val v: OverValues)
    data class OfTextBox(val v: Box<String>)
    data class OfTexts(val v: Values<String>)
    data class OfNumberBox(val v: Box<Int>)
    data class OfFlagBox(val v: Box<Boolean>)
    data class OfAnyBox(val v: Box<Any>)
    data class OfStarBox(val v: Box<*>)
    data class OfTextList(val v: Box<List<String>>)
    data class OfTextMap(val v: Box<Map<String, List<Int>>>)
    data class OfKeyedByText(val v: Keyed<String>)
    data class OfLongBoxes(val v: List<Box<Long>>)
    data class OfOwnBound(val v: BoundBase<Base>)
    data class OfBoundText(val v: BoundText<String>)
    data class OfBoundInt(val v: BoundNumber<Int>)

    /** A [type] whose property [member] is refused: [owner] is the class that holds it, and [of] the value class. */
    private class Refused(
        val type: Class<*>,
        val of: Class<*>,
        val owner: Class<*> = type,
        val member: String = "v",
    )

    private val refused = listOf(
        Refused(OfBox::class.java, Box::class.java),
        Refused(OfPolymorphicBox::class.java, Box::class.java),
        Refused(OfListInBox::class.java, Box::class.java),
        Refused(OfBoxInBox::class.java, Box::class.java),
        Refused(OfValues::class.java, Values::class.java),
        Refused(OfPolymorphicValues::class.java, Values::class.java),
        Refused(OfNullableValues::class.java, Values::class.java),
        Refused(OfByKey::class.java, ByKey::class.java),
        Refused(OfMaybe::class.java, Maybe::class.java),
        Refused(OfSecond::class.java, Second::class.java),
        Refused(OfOverBox::class.java, Box::class.java),
        Refused(OfNullableBoxOfTender::class.java, Box::class.java),
        Refused(OfAssignedBox::class.java, Box::class.java),
        Refused(OfAssignedPayments::class.java, Values::class.java),
        Refused(OfLong::class.java, Box::class.java),
        Refused(OfShort::class.java, Box::class.java),
        Refused(OfByte::class.java, Box::class.java),
        Refused(OfFloat::class.java, Box::class.java),
        Refused(OfDouble::class.java, Box::class.java),
        Refused(OfChar::class.java, Box::class.java),
        Refused(OfBigInteger::class.java, Box::class.java),
        Refused(OfBigDecimal::class.java, Box::class.java),
        Refused(OfUuid::class.java, Box::class.java),
        Refused(OfInstant::class.java, Box::class.java),
        Refused(OfDate::class.java, Box::class.java),
        Refused(OfDuration::class.java, Box::class.java),
        Refused(OfKind::class.java, Box::class.java),
        Refused(OfTree::class.java, Box::class.java),
        Refused(OfArray::class.java, Box::class.java),
        Refused(OfInts::class.java, Box::class.java),
        Refused(OfSet::class.java, Box::class.java),
        Refused(OfLongs::class.java, Values::class.java),
        Refused(OfListOfLongs::class.java, Box::class.java),
        Refused(OfMapOfUuids::class.java, Box::class.java),
        Refused(OfMapByInt::class.java, Box::class.java),
        Refused(OfKeyedByInt::class.java, Keyed::class.java),
        Refused(OfCode::class.java, Box::class.java),
        Refused(OfStarInBox::class.java, Box::class.java),
        Refused(OfNarrowBound::class.java, BoundBase::class.java),
        Refused(OfNarrowNumber::class.java, BoundNumber::class.java),
        Refused(OfOutcome::class.java, BoundOutcome::class.java),
        Refused(OfPaged::class.java, Box::class.java),
        Refused(OfParameter::class.java, Values::class.java),
        Refused(OfPage::class.java, Box::class.java, owner = Page::class.java),
        Refused(OfPageOfValues::class.java, Values::class.java, owner = PageOfValues::class.java),
    )

    /** The ways a module may declare a schema for the property: not at all, for the value class, for the property. */
    private fun overridesOf(row: Refused): Map<String, Map<String, String>> = mapOf(
        "no override" to emptyMap(),
        "the value class's schema declared" to mapOf(row.of.name to ANY_OBJECT),
        "the property's schema declared" to mapOf("${row.owner.name}#${row.member}" to ANY_OBJECT),
    )

    @TestFactory
    fun `a property whose type argument the JVM does not keep is refused, whatever schema is declared`() =
        refused.flatMap { row ->
            ValueClassPayload.entries.map { payload ->
                DynamicTest.dynamicTest("${row.type.simpleName}, ${payload.name.lowercase()}") {
                    val let = overridesOf(row).mapNotNull { (declared, overrides) ->
                        val outcome = outcomeOf(row.type, payload, overrides)
                        val told = outcome != null && NOT_OVERRIDABLE in outcome &&
                            "${row.owner.name}#${row.member}" in outcome && row.of.name in outcome
                        if (told) null else "$declared: ${outcome ?: "generated"}"
                    }
                    let.assert().describedAs("not refused for good").isEmpty()
                }
            }
        }

    /** A [value] that reads back as itself, and the schemas a module declares for the value classes it holds boxed. */
    private class Kept(val value: Any, val overrides: Map<String, String> = emptyMap())

    @TestFactory
    fun `a property whose type the JVM keeps builds, and reads back as itself`() = listOf(
        Kept(OfAssigned().with(Values(listOf(Item("s"))))),
        Kept(OfMerged().with(Item("s"))),
        Kept(OfNullableBox(Box(Card("4111"))), mapOf(Box::class.java.name to ANY_OBJECT)),
        Kept(OfBoxes(listOf(Box(Card("4111")))), mapOf(Box::class.java.name to ANY_OBJECT)),
        Kept(OfBounded(Bounded(Card("4111")))),
        Kept(OfTagged(Tagged(Card("4111")))),
        Kept(OfOverValues(OverValues(Values(listOf(Card("4111")))))),
        Kept(OfTextBox(Box("t"))),
        Kept(OfTexts(Values(listOf("t")))),
        Kept(OfNumberBox(Box(1))),
        Kept(OfFlagBox(Box(true))),
        Kept(OfAnyBox(Box("t"))),
        Kept(OfStarBox(Box("t"))),
        Kept(OfTextList(Box(listOf("t")))),
        Kept(OfTextMap(Box(mapOf("a" to listOf(1))))),
        Kept(OfKeyedByText(Keyed(mapOf("a" to 1)))),
        Kept(OfLongBoxes(listOf(Box(1L))), mapOf(Box::class.java.name to ANY_OBJECT)),
        Kept(OfOwnBound(BoundBase(Base("a")))),
        Kept(OfBoundText(BoundText("t"))),
        Kept(OfBoundInt(BoundNumber(1))),
    ).flatMap { row ->
        val type = row.value.javaClass
        ValueClassPayload.entries.map { payload ->
            DynamicTest.dynamicTest("${type.simpleName}, ${payload.name.lowercase()}") {
                outcomeOf(type, payload, row.overrides).assert().describedAs("refused").isNull()
            }
        } + DynamicTest.dynamicTest("${type.simpleName}, read back") {
            requireReadBack(row.value)
        }
    }
}
