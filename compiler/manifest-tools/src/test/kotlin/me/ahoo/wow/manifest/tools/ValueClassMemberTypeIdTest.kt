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
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.BareBox
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.BareLong
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.BareMaybe
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.BareOptional
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.BareText
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.Box
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.Card
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.Done
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.Given
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.Item
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.ItemByFunction
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.Items
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.Ok
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.Outcome
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.Payment
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.Res
import me.ahoo.wow.manifest.tools.ValueClassNestingTest.Tender
import me.ahoo.wow.manifest.tools.ValueClassPayloads.outcomeOf
import me.ahoo.wow.manifest.tools.ValueClassRow.Companion.READ
import me.ahoo.wow.manifest.tools.ValueClassRow.Companion.kept
import me.ahoo.wow.manifest.tools.ValueClassRow.Companion.refused
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.ser.std.StdSerializer
import java.io.Serializable
import java.math.BigDecimal
import java.util.Optional
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What a `@JsonValue` member gives in the place of its class, followed to the value that is written (#11049): a class
 * with a type id has one place for it, which a type id within, a `null` or a bare scalar takes, however far within and
 * whether the JVM has the member give a value class or what that one holds.
 */
class ValueClassMemberTypeIdTest {
    private val item = Item("s")
    private val tender = Tender(Card("4111"))
    private val box = BareBox(item)

    // Declared as a value class: the JVM has the member give what that one holds.

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Settled

    @JsonTypeName("paid")
    data class Paid
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: Tender) : Settled

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface SettledByFunction

    @JsonTypeName("paid")
    data class PaidByFunction(private val number: String) : SettledByFunction {
        @JsonValue
        fun json(): Tender = Tender(Card(number))

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: Payment): PaidByFunction = PaidByFunction((json as Card).number)
        }
    }

    @JvmInline
    value class OverTender(val tender: Tender)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface SettledOver

    @JsonTypeName("paid")
    data class PaidOver(private val held: OverTender) : SettledOver {
        @JsonValue
        fun json(): OverTender = held

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: Payment): PaidOver = PaidOver(OverTender(Tender(json)))
        }
    }

    /** Over one subtype alone, a final class, which has the type id as well. */
    @JvmInline
    value class CardBox(val card: Card)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface SettledByCard

    @JsonTypeName("paid")
    data class PaidByCard(private val held: CardBox) : SettledByCard {
        @JsonValue
        fun json(): CardBox = held

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: Card): PaidByCard = PaidByCard(CardBox(json))
        }
    }

    /** Its member is its supertype's, which gives a type parameter of its own. */
    abstract class Gives<T>(@get:JsonValue val v: T) {
        override fun equals(other: Any?): Boolean = other is Gives<*> && other.javaClass == javaClass && other.v == v
        override fun hashCode(): Int = v.hashCode()
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface SettledBySupertype

    @JsonTypeName("paid")
    class PaidBySupertype(v: Tender) : Gives<Tender>(v), SettledBySupertype {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: Payment): PaidBySupertype = PaidBySupertype(Tender(json))
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface BoxedBySupertype

    @JsonTypeName("box")
    class BoxBySupertype(v: BareBox) : Gives<BareBox>(v), BoxedBySupertype {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: Item): BoxBySupertype = BoxBySupertype(BareBox(json))
        }
    }

    /** What its supertype's member gives may be null, as it says itself in the supertype's type argument. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface MaybeBySupertype

    @JsonTypeName("maybe")
    class MaybeBoxBySupertype(v: BareBox?) : Gives<BareBox?>(v), MaybeBySupertype {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: Item?): MaybeBoxBySupertype = MaybeBoxBySupertype(json?.let(::BareBox))
        }
    }

    abstract class GivesSecond<A, B>(val a: A, @get:JsonValue val v: B)

    abstract class GivesSecondOfText<B>(v: B) : GivesSecond<String?, B>(null, v)

    /** The same through one more, beside another type argument, which is nullable. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface MaybeByTwo

    @JsonTypeName("maybe")
    class MaybeBoxByTwo(v: BareBox?) : GivesSecondOfText<BareBox?>(v), MaybeByTwo {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: Item?): MaybeBoxByTwo = MaybeBoxByTwo(json?.let(::BareBox))
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface BoxedByTwo

    @JsonTypeName("box")
    class BoxByTwo(v: BareBox) : GivesSecondOfText<BareBox>(v), BoxedByTwo {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: Item): BoxByTwo = BoxByTwo(BareBox(json))
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface MaybeSettled

    @JsonTypeName("maybe")
    data class MaybePaid(private val held: BareMaybe) : MaybeSettled {
        @JsonValue
        fun json(): BareMaybe = held

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: Item?): MaybePaid = MaybePaid(BareMaybe(json))
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface NullableSettled

    @JsonTypeName("nullable")
    data class NullablePaid(private val held: Items?) : NullableSettled {
        @JsonValue
        fun json(): Items? = held

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: List<Item>?): NullablePaid = NullablePaid(json?.let(::Items))
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface OptionalSettled

    @JsonTypeName("optional")
    data class OptionalPaid(private val held: BareOptional) : OptionalSettled {
        @JsonValue
        fun json(): BareOptional = held

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: Optional<Item>): OptionalPaid = OptionalPaid(BareOptional(json))
        }
    }

    /** The JVM has it give an `Object`, around which Jackson writes the type id, and a card then without its own. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface SettledInBox

    @JsonTypeName("paid")
    data class PaidInBox(private val held: Box<Payment>) : SettledInBox {
        @JsonValue
        fun json(): Box<Payment> = held

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: Payment): PaidInBox = PaidInBox(Box(json))
        }
    }

    /** With no type id but the one that another class or a property gives. */
    data class PlainPaid(private val held: Tender) {
        @JsonValue
        fun json(): Tender = held

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: Payment): PlainPaid = PlainPaid(Tender(json))
        }
    }

    @Target(AnnotationTarget.FIELD)
    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    @JsonSubTypes(JsonSubTypes.Type(PlainPaid::class, name = "paid"))
    annotation class ListsPaid

    data class OfPaid(val v: Settled)
    data class OfPaidItself(val v: Paid)
    data class OfPaidList(val v: List<Settled>)
    data class OfPaidByFunction(val v: SettledByFunction)
    data class OfPaidOver(val v: SettledOver)
    data class OfPaidByCard(val v: SettledByCard)
    data class OfPaidBySupertype(val v: SettledBySupertype)
    data class OfPaidInBox(val v: SettledInBox)
    data class OfMaybePaid(val v: MaybeSettled)
    data class OfNullablePaid(val v: NullableSettled)
    data class OfOptionalPaid(val v: OptionalSettled)
    data class OfPlainPaidRes(val v: Res<PlainPaid>)
    data class OfPlainPaidNamed(@field:ListsPaid val v: PlainPaid)
    data class OfPlainPaid(val v: PlainPaid, val a: List<PlainPaid>)
    data class OfBoxBySupertype(val v: BoxedBySupertype)
    data class OfMaybeBoxBySupertype(val v: MaybeBySupertype)
    data class OfMaybeBoxByTwo(val v: MaybeByTwo)
    data class OfBoxByTwo(val v: BoxedByTwo)

    @TestFactory
    fun `a member declared as a value class is held to the type id of its class`(): List<DynamicTest> = listOf(
        refused(OfPaid(Paid(tender)), Tender::class.java, OF_ITS_OWN),
        refused(OfPaidItself(Paid(tender)), Tender::class.java, OF_ITS_OWN),
        refused(OfPaidList(listOf(Paid(tender))), Tender::class.java, OF_ITS_OWN),
        refused(OfPaidByFunction(PaidByFunction("4111")), Tender::class.java, OF_ITS_OWN),
        refused(OfPaidOver(PaidOver(OverTender(tender))), OverTender::class.java, OF_ITS_OWN),
        refused(OfPaidByCard(PaidByCard(CardBox(Card("4111")))), CardBox::class.java, OF_ITS_OWN),
        refused(OfPaidBySupertype(PaidBySupertype(tender)), Tender::class.java, OF_ITS_OWN),
        refused(OfPaidInBox(PaidInBox(Box(Card("4111")))), Box::class.java, OF_ITS_OWN),
        refused(OfPlainPaidRes(Done(PlainPaid(tender))), Tender::class.java, OF_ITS_OWN),
        refused(OfPlainPaidNamed(PlainPaid(tender)), Tender::class.java, OF_ITS_OWN),
        refused(OfMaybePaid(MaybePaid(BareMaybe(null))), BareMaybe::class.java, MAYBE_NULL),
        refused(OfNullablePaid(NullablePaid(null)), Items::class.java, MAYBE_NULL),
        refused(OfOptionalPaid(OptionalPaid(BareOptional(Optional.empty()))), BareOptional::class.java, MAYBE_NULL),
        kept(OfPlainPaid(PlainPaid(tender), listOf(PlainPaid(tender))), PlainPaid::class.java),
        kept(OfBoxBySupertype(BoxBySupertype(box)), BoxBySupertype::class.java),
        refused(OfMaybeBoxBySupertype(MaybeBoxBySupertype(null)), BareBox::class.java, MAYBE_NULL),
        refused(OfMaybeBoxByTwo(MaybeBoxByTwo(null)), BareBox::class.java, MAYBE_NULL),
        kept(OfBoxByTwo(BoxByTwo(box)), BoxByTwo::class.java),
    ).flatMap { it.tests() }

    // What is written under the class's type id, and read by a creator of what the JVM has the member give.

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Whole

    @JsonTypeName("items")
    data class WholeItems(private val held: Items) : Whole {
        @JsonValue
        fun json(): Items = held

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: List<Item>): WholeItems = WholeItems(Items(json))
        }
    }

    @JsonTypeName("box")
    data class WholeBox(private val held: BareBox) : Whole {
        @JsonValue
        fun json(): BareBox = held

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: Item): WholeBox = WholeBox(BareBox(json))
        }
    }

    /** Jackson writes the type id around a text that a member declared as one gives. */
    @JsonTypeName("text")
    data class WholeText
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: BareText) : Whole

    @JsonTypeName("long")
    data class WholeLong
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: BareLong) : Whole

    @JvmInline
    value class Amount(val number: Number)

    @JsonTypeName("amount")
    data class WholeAmount(private val held: Amount) : Whole {
        @JsonValue
        fun json(): Amount = held

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: Number): WholeAmount = WholeAmount(Amount(json))
        }
    }

    /** Held as an `Object`, around which Jackson writes the type id, whatever type id the value has within. */
    @JsonTypeName("boxed")
    data class WholeTender(private val held: Box<Tender>) : Whole {
        @JsonValue
        fun json(): Box<Tender> = held

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: Payment): WholeTender = WholeTender(Box(Tender(json)))
        }
    }

    /** The member gives the item, of which the value class's own function is not asked. */
    @JsonTypeName("function")
    data class WholeFunction(private val held: ItemByFunction) : Whole {
        @JsonValue
        fun json(): ItemByFunction = held

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: Item): WholeFunction = WholeFunction(ItemByFunction(json))
        }
    }

    data class OfWhole(val v: List<Whole>)

    @TestFactory
    fun `a member declared as a value class that leaves the type id its place builds`(): List<DynamicTest> = kept(
        OfWhole(
            listOf(
                WholeItems(Items(listOf(item))),
                WholeBox(box),
                WholeText(BareText("a")),
                WholeLong(BareLong(7)),
                WholeAmount(Amount(7)),
                WholeTender(Box(tender)),
                WholeFunction(ItemByFunction(item)),
            ),
        ),
        *Whole::class.sealedSubclasses.map { it.java }.toTypedArray(),
    ).tests()

    // Written by a serializer of its author's, which is given the type id and writes it, whatever the value class holds.

    class StampWriter : StdSerializer<Stamp>(Stamp::class.java) {
        override fun serialize(value: Stamp, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.text.orEmpty())
        }

        override fun serializeWithType(
            value: Stamp,
            gen: JsonGenerator,
            ctxt: SerializationContext,
            typeSer: TypeSerializer,
        ) {
            val typeId = typeSer.writeTypePrefix(gen, ctxt, typeSer.typeId(value, JsonToken.VALUE_STRING))
            serialize(value, gen, ctxt)
            typeSer.writeTypeSuffix(gen, ctxt, typeId)
        }
    }

    class StampReader : StdDeserializer<Stamp>(Stamp::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Stamp = Stamp(p.string)
    }

    @JvmInline
    @JsonSerialize(using = StampWriter::class)
    @JsonDeserialize(using = StampReader::class)
    value class Stamp(val text: String?)

    data class OfStampRes(val v: Res<Stamp>)
    data class OfStampOutcome(val v: Outcome<Stamp>)

    @TestFactory
    fun `a value class that its author writes under a type id builds`(): List<DynamicTest> = listOf(
        kept(OfStampRes(Done(Stamp("a"))), Done::class.java, Stamp::class.java),
        kept(OfStampOutcome(Ok(Stamp("a"))), Ok::class.java, Stamp::class.java),
    ).flatMap { it.tests() }

    // A scalar that Jackson writes bare, held as a supertype of one.

    @JvmInline
    value class OverAmount(val amount: Amount)

    @JvmInline
    value class Text(val text: CharSequence)

    @JvmInline
    value class Anything(val any: Any)

    @JvmInline
    value class OneSerializable(val any: Serializable)

    @JvmInline
    value class OneComparable(val any: Comparable<*>)

    /** The JVM holds it as a number, whatever its argument is. */
    @JvmInline
    value class BoundedNumber<T : Number>(val value: T)

    data class OfNumberRes(val v: Res<Box<Number>>)
    data class OfCharsRes(val v: Res<Box<CharSequence>>)
    data class OfComparableRes(val v: Res<Box<Comparable<*>>>)
    data class OfSerializableRes(val v: Res<Box<Serializable>>)
    data class OfDecimalRes(val v: Res<Box<BigDecimal>>)
    data class OfAmountRes(val v: Res<Amount>)
    data class OfOverAmountRes(val v: Res<OverAmount>)
    data class OfBoxedAmountRes(val v: Res<Box<Amount>>)
    data class OfBoundedRes(val v: Res<BoundedNumber<Number>>)
    data class OfBoundedIntRes(val v: Res<BoundedNumber<Int>>)
    data class OfTextRes(val v: Res<Text>)
    data class OfAnythingRes(val v: Res<Anything>)
    data class OfOneSerializableRes(val v: Res<OneSerializable>)
    data class OfOneComparableRes(val v: Res<OneComparable>)
    data class OfGivenAmountOutcome(val v: Outcome<Given<Amount>>)
    data class OfGivenNumberRes(val v: Res<Box<Given<Number>>>)
    data class OfBoxedIntRes(val v: Res<Box<Given<Box<Int>>>>)
    data class OfBoxedIntOutcome(val v: Outcome<Given<Box<Int>>>)
    data class OfBoxedLongOutcome(val v: Outcome<Given<Box<Long>>>)

    @TestFactory
    fun `a value that may be a scalar written bare is refused, however it is declared`(): List<DynamicTest> = listOf(
        refused(OfNumberRes(Done(Box(7))), Box::class.java, WITHOUT_ONE),
        refused(OfCharsRes(Done(Box("a"))), Box::class.java, WITHOUT_ONE),
        refused(OfComparableRes(Done(Box("a"))), Box::class.java, WITHOUT_ONE),
        refused(OfSerializableRes(Done(Box("a"))), Box::class.java, WITHOUT_ONE),
        kept(OfDecimalRes(Done(Box(BigDecimal("1.5")))), Done::class.java),
        // Held by the JVM as a number or a text of any class, it is written by that, and with the type id.
        kept(OfAmountRes(Done(Amount(7))), Done::class.java),
        kept(OfOverAmountRes(Done(OverAmount(Amount(7)))), Done::class.java),
        kept(OfBoxedAmountRes(Done(Box(Amount(7)))), Done::class.java, Amount::class.java),
        kept(OfBoundedRes(Done(BoundedNumber<Number>(7))), Done::class.java),
        kept(OfTextRes(Done(Text("a"))), Done::class.java),
        refused(OfBoundedIntRes(Done(BoundedNumber(7))), BoundedNumber::class.java, WITHOUT_ONE),
        refused(OfAnythingRes(Done(Anything(7))), Anything::class.java, WITHOUT_ONE),
        refused(OfOneSerializableRes(Done(OneSerializable("a"))), OneSerializable::class.java, WITHOUT_ONE),
        refused(OfOneComparableRes(Done(OneComparable("a"))), OneComparable::class.java, WITHOUT_ONE),
        kept(OfGivenAmountOutcome(Ok(Given(Amount(7)))), Ok::class.java, Given::class.java),
        // A member declared as one is written with the type id around it, but for one in another value class.
        kept(OfGivenNumberRes(Done(Box(Given(7)))), Done::class.java, Given::class.java),
        refused(OfBoxedIntRes(Done(Box(Given(Box(7))))), Box::class.java, WITHOUT_ONE),
        refused(OfBoxedIntOutcome(Ok(Given(Box(7)))), Ok::class.java, NOT_READ),
        kept(OfBoxedLongOutcome(Ok(Given(Box(7L)))), Ok::class.java, Given::class.java),
    ).flatMap { it.tests() }

    // Through a reference, and through more than one member.

    data class MaybeGiven
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: Item?)

    data class OfOptionalTenderOutcome(val v: Outcome<Given<Optional<Tender>>>)
    data class OfOptionalTenderRes(val v: Res<Box<Given<Optional<Tender>>>>)
    data class OfOptionalOutcome(val v: Outcome<Given<Optional<Item>>>)
    data class OfOptionalRes(val v: Res<Box<Given<Optional<Item>>>>)
    data class OfMaybeGivenOutcome(val v: Outcome<MaybeGiven>)
    data class OfGivenTwiceRes(val v: Res<Given<Given<Tender>>>)
    data class OfGivenTwiceBoxRes(val v: Res<Given<Given<BareBox>>>)
    data class OfDoneRes(val v: Res<Done<BareBox>>)

    @TestFactory
    fun `a value is followed through a reference and through each member to the one that is written`() = listOf(
        refused(OfOptionalTenderOutcome(Ok(Given(Optional.of(tender)))), Ok::class.java, NOT_READ),
        refused(OfOptionalTenderRes(Done(Box(Given(Optional.of(tender))))), Box::class.java, OF_ITS_OWN),
        refused(OfOptionalOutcome(Ok(Given(Optional.empty()))), Ok::class.java, MAYBE_NULL),
        refused(OfOptionalRes(Done(Box(Given(Optional.empty())))), Box::class.java, MAYBE_NULL),
        refused(OfMaybeGivenOutcome(Ok(MaybeGiven(null))), Ok::class.java, MAYBE_NULL),
        refused(OfGivenTwiceRes(Done(Given(Given(tender)))), Tender::class.java, OF_ITS_OWN),
        kept(OfGivenTwiceBoxRes(Done(Given(Given(box)))), Done::class.java, Given::class.java),
        // Its class has a type id too, in the place of which that of the one that gives it is written.
        refused(OfDoneRes(Done(Done(box))), BareBox::class.java, OF_ITS_OWN),
    ).flatMap { it.tests() }

    // Whose type arguments grow, by what a member gives.

    data class Grows<T>(@get:JsonValue val next: Grows<List<T>>?)

    @JsonTypeName("grows")
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    data class GrowsInBox(val id: String) {
        @JsonValue
        fun json(): Box<Grows<String>?> = Box(null)
    }

    /** What its creator takes is written by no property, so nothing before tells that it grows. */
    @JvmInline
    value class ReadsGrows(val id: String) {
        @JsonValue
        fun json(): List<String> = listOf(id)

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: GrowsInBox): ReadsGrows = ReadsGrows(json.id)
        }
    }

    data class OfReadsGrows(val v: ReadsGrows)
    data class OfGrowsInBox(val v: GrowsInBox)

    @Test
    fun `one whose type arguments grow within what a member gives is refused, and does not end the stack`() {
        ValueClassPayload.entries.forEach { payload ->
            outcomeOf(OfGrowsInBox::class.java, payload).orEmpty().assert().describedAs("$payload")
                .contains(OfGrowsInBox::class.java.name, Grows::class.java.name, "ever deeper types")
        }
        READ.forEach { payload ->
            outcomeOf(OfReadsGrows::class.java, payload).orEmpty().assert().describedAs("$payload")
                .contains("${OfReadsGrows::class.java.name}#v", Grows::class.java.name, "whose arguments grow")
        }
    }

    // Read by a creator that takes a value class, which the JVM has take what that one holds.

    data class TakesItems
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: Items)

    data class TakesMaybeItems
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: Items?)

    data class TakesFunction
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: ItemByFunction)

    /** An `Object` takes the value class too: it reads as a box of a box. */
    data class TakesBox
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: Box<String>)

    data class TakesByFunction(private val held: BareBox) {
        @JsonValue
        fun json(): BareBox = held

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: BareBox): TakesByFunction = TakesByFunction(json)
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Taking

    @JsonTypeName("items")
    data class TakesTypedItems
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: Items) : Taking

    /** Jackson has a creator of a text and of a number of its own, which gives what the value class holds. */
    data class TakesText
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: BareText)

    /** The JVM has it take the value class itself. */
    data class TakesMaybeLong
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: BareLong?)

    // Marked where Jackson does not look: a constructor of a default value, or beside the primary one.

    data class DefaultItems
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: Items = Items(emptyList()))

    data class DefaultMaybeItems
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: Items? = null)

    data class DefaultText
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: BareText = BareText("d"))

    /** Kotlin's own are compiled so as well; `@JsonValue` returns nullable `Duration?` so it is boxed (#10531). */
    data class DefaultTime
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(val v: Duration = Duration.ZERO) {
        @JsonValue
        fun json(): Duration? = v
    }

    data class TakesLong
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: BareLong)

    /** Of no mode, it takes the one value too, as its class has a `@JsonValue` member. */
    data class DefaultOfNoMode @JsonCreator constructor(@get:JsonValue val v: Items = Items(emptyList()))

    data class SecondaryItems(private val id: String, private val held: Items) {
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        constructor(held: Items) : this("a", held)

        @JsonValue
        fun json(): Items = held
    }

    /** Nothing marks it, so Jackson takes its one constructor. */
    data class UnmarkedDefaultText(@get:JsonValue val v: BareText = BareText("d"))

    /** Jackson takes the function that it sees, of a list and of a text. */
    data class DefaultItemsByFunction
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: Items = Items(emptyList())) {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: List<Item>): DefaultItemsByFunction = DefaultItemsByFunction(Items(json))
        }
    }

    data class DefaultTextByFunction
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val v: BareText = BareText("d")) {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(json: String): DefaultTextByFunction = DefaultTextByFunction(BareText(json))
        }
    }

    // Written as an object and read by its properties, for which no mark on a constructor is asked.

    data class ByProperties
    @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
    constructor(val v: Items = Items(emptyList())) {
        @JsonValue
        fun json(): Map<String, Items> = mapOf("v" to v)
    }

    data class ByPropertiesAlone(val v: Items, val n: Int) {
        @JsonCreator(mode = JsonCreator.Mode.DISABLED)
        constructor(v: Items) : this(v, 1)

        @JsonValue
        fun json(): Map<String, Any> = mapOf("v" to v, "n" to n)
    }

    data class OfDefaultItems(val v: DefaultItems)
    data class OfDefaultMaybeItems(val v: DefaultMaybeItems)
    data class OfDefaultText(val v: DefaultText)
    data class OfDefaultTexts(val v: List<DefaultText>)
    data class OfDefaultTime(val v: DefaultTime)
    data class OfTakesLong(val v: TakesLong)
    data class OfSecondaryItems(val v: SecondaryItems)
    data class OfUnmarkedDefaultText(val v: UnmarkedDefaultText)
    data class OfDefaultItemsByFunction(val v: DefaultItemsByFunction)
    data class OfDefaultTextByFunction(val v: DefaultTextByFunction)
    data class OfDefaultOfNoMode(val v: DefaultOfNoMode)
    data class OfByProperties(val v: ByProperties)
    data class OfByPropertiesAlone(val v: ByPropertiesAlone)

    /** Kotlin puts the mark on a synthetic constructor, and on the one of no parameter where there is a default. */
    @TestFactory
    fun `a creator that takes a value class and that Jackson does not see is refused where it is read`(): List<DynamicTest> {
        val items = Items(listOf(item))
        fun refusedUnseen(value: Any, of: Class<*>, by: Class<*>) =
            refused(value, of, "whose mark Jackson does not see", READ, declared = listOf(by))
        return listOf(
            refusedUnseen(OfDefaultItems(DefaultItems(items)), Items::class.java, DefaultItems::class.java),
            refusedUnseen(
                OfDefaultMaybeItems(DefaultMaybeItems(items)),
                Items::class.java,
                DefaultMaybeItems::class.java,
            ),
            refusedUnseen(OfDefaultText(DefaultText(BareText("a"))), BareText::class.java, DefaultText::class.java),
            refusedUnseen(
                OfDefaultTexts(listOf(DefaultText(BareText("a")))),
                BareText::class.java,
                DefaultText::class.java,
            ),
            refusedUnseen(OfDefaultTime(DefaultTime(1.seconds)), Duration::class.java, DefaultTime::class.java),
            refusedUnseen(OfSecondaryItems(SecondaryItems("a", items)), Items::class.java, SecondaryItems::class.java),
            kept(OfTakesLong(TakesLong(BareLong(1L))), TakesLong::class.java),
            kept(OfUnmarkedDefaultText(UnmarkedDefaultText(BareText("a"))), UnmarkedDefaultText::class.java),
            kept(OfDefaultItemsByFunction(DefaultItemsByFunction(items)), DefaultItemsByFunction::class.java),
            kept(OfDefaultTextByFunction(DefaultTextByFunction(BareText("a"))), DefaultTextByFunction::class.java),
            refusedUnseen(OfDefaultOfNoMode(DefaultOfNoMode(items)), Items::class.java, DefaultOfNoMode::class.java),
            kept(OfByProperties(ByProperties(items)), ByProperties::class.java, Items::class.java),
            kept(OfByPropertiesAlone(ByPropertiesAlone(items, 2)), ByPropertiesAlone::class.java),
        ).flatMap { it.tests() }
    }

    data class OfTakesItems(val v: TakesItems)
    data class OfTakesMaybeItems(val v: TakesMaybeItems)
    data class OfTakesFunction(val v: TakesFunction)
    data class OfTakesBox(val v: TakesBox)
    data class OfTakesByFunction(val v: TakesByFunction)
    data class OfTakesTypedItems(val v: Taking)
    data class OfTakesText(val v: TakesText)
    data class OfTakesMaybeLong(val v: TakesMaybeLong)
    data class OfTakesItemsList(val v: List<TakesItems>)

    /** The class that is written as its member is its author's to describe. */
    private fun refusedTaken(value: Any, of: Class<*>, by: Class<*>) =
        refused(value, of, "as what it holds, and Jackson gives that the value class", READ, declared = listOf(by))

    @TestFactory
    fun `a creator that takes a value class as what it holds is refused where it is read`(): List<DynamicTest> {
        val items = Items(listOf(item))
        val byItems = TakesItems::class.java
        return listOf(
            refusedTaken(OfTakesItems(TakesItems(items)), Items::class.java, byItems),
            refusedTaken(OfTakesItemsList(listOf(TakesItems(items))), Items::class.java, byItems),
            refusedTaken(OfTakesMaybeItems(TakesMaybeItems(items)), Items::class.java, TakesMaybeItems::class.java),
            refusedTaken(OfTakesTypedItems(TakesTypedItems(items)), Items::class.java, TakesTypedItems::class.java),
            refusedTaken(
                OfTakesFunction(TakesFunction(ItemByFunction(item))),
                ItemByFunction::class.java,
                TakesFunction::class.java,
            ),
            refusedTaken(OfTakesBox(TakesBox(Box("a"))), Box::class.java, TakesBox::class.java),
            refusedTaken(OfTakesByFunction(TakesByFunction(box)), BareBox::class.java, TakesByFunction::class.java),
            kept(OfTakesText(TakesText(BareText("a"))), TakesText::class.java),
            kept(OfTakesMaybeLong(TakesMaybeLong(BareLong(7))), TakesMaybeLong::class.java),
        ).flatMap { it.tests() }
    }

    private companion object {
        const val NOT_READ = "beside which its type id is not read"
        const val MAYBE_NULL = "may be written as null"
        const val OF_ITS_OWN = "is read by one of its own, which Jackson does not write beside it"
        const val WITHOUT_ONE = "it holds without one"
    }
}
