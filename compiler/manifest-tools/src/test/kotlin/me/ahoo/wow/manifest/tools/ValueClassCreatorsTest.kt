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

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.wow.manifest.tools.ValueClassRow.Companion.READ
import me.ahoo.wow.manifest.tools.ValueClassRow.Companion.kept
import me.ahoo.wow.manifest.tools.ValueClassRow.Companion.refused
import org.junit.jupiter.api.TestFactory
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.ser.std.ToStringSerializer
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.util.Optional
import java.util.UUID

/**
 * Which `@JsonCreator` of a value class reads what Wow's JSON writes of it (#11049): the one it has, that takes a type
 * the class itself has, and that reads the kind of JSON the value class is written as.
 */
class ValueClassCreatorsTest {
    data class Item(val sku: String)
    data class SkuOnly(val sku: String)
    enum class Size { SMALL, LARGE }
    enum class Fit { SMALL }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Payment

    @JsonTypeName("card")
    data class Card(val number: String) : Payment

    /** Its reader is its own. */
    @JsonDeserialize(using = OwnReader::class)
    data class Own(val text: String)

    class OwnReader : StdDeserializer<Own>(Own::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Own =
            Own(p.readValueAsTree<JsonNode>().toString())
    }

    /** Text is read by its creator, which takes some. */
    data class Reference
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val text: String) {
        init {
            require(text.startsWith("ref-"))
        }
    }

    // One that takes another kind of JSON than is written.

    @JvmInline
    value class LongByText(val value: Long) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(text: String): LongByText = LongByText(text.toLong())
        }
    }

    @JvmInline
    value class TextByLong(val value: String) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(number: Long): TextByLong = TextByLong("$number")
        }
    }

    @JvmInline
    value class TextByFlag(val value: String) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(flag: Boolean): TextByFlag = TextByFlag("$flag")
        }
    }

    @JvmInline
    value class FlagByText(val value: Boolean) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(text: String): FlagByText = FlagByText(text.toBoolean())
        }
    }

    /** Read well up to the greatest `Int`. */
    @JvmInline
    value class LongByInt(val value: Long) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(number: Int): LongByInt = LongByInt(number.toLong())
        }
    }

    @JvmInline
    value class BigByLong(val value: BigInteger) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(number: Long): BigByLong = BigByLong(BigInteger.valueOf(number))
        }
    }

    /** Read as the nearest `Float`, which is another number. */
    @JvmInline
    value class DoubleByFloat(val value: Double) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(number: Float): DoubleByFloat = DoubleByFloat(number.toDouble())
        }
    }

    @JvmInline
    value class DecimalByDouble(val value: BigDecimal) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(number: Double): DecimalByDouble = DecimalByDouble(number.toBigDecimal())
        }
    }

    @JvmInline
    value class DoubleByInt(val value: Double) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(number: Int): DoubleByInt = DoubleByInt(number.toDouble())
        }
    }

    @JvmInline
    value class ItemByText(val value: Item) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(sku: String): ItemByText = ItemByText(Item(sku))
        }
    }

    /** What its one parameter is named, no value class's reader asks. */
    @JvmInline
    value class ItemByName(val value: Item) {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
            fun of(@JsonProperty("sku") sku: String): ItemByName = ItemByName(Item(sku))
        }
    }

    @JvmInline
    value class ItemByList(val value: Item) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(all: List<Item>): ItemByList = ItemByList(all.first())
        }
    }

    @JvmInline
    value class PaymentByText(val value: Payment) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(number: String): PaymentByText = PaymentByText(Card(number))
        }
    }

    @JvmInline
    value class TextByItem(val value: String) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(item: Item): TextByItem = TextByItem(item.sku)
        }
    }

    @JvmInline
    value class TextsByText(val value: List<String>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(text: String): TextsByText = TextsByText(text.split(','))
        }
    }

    @JvmInline
    value class LongsByTexts(val value: List<Long>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(texts: List<String>): LongsByTexts = LongsByTexts(texts.map { it.toLong() })
        }
    }

    @JvmInline
    value class ByNameOfTexts(val value: Map<String, Long>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(texts: Map<String, String>): ByNameOfTexts = ByNameOfTexts(texts.mapValues { it.value.toLong() })
        }
    }

    @JvmInline
    value class MaybeByText(val value: Optional<Long>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(text: String): MaybeByText = MaybeByText(Optional.of(text.toLong()))
        }
    }

    /** One of its constants is no constant of the other. */
    @JvmInline
    value class SizeByFit(val value: Size) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(fit: Fit): SizeByFit = SizeByFit(Size.valueOf(fit.name))
        }
    }

    @JvmInline
    value class Count(val value: Long)

    /** Written as the number within the value class it holds. */
    @JvmInline
    value class CountByText(val value: Count) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(text: String): CountByText = CountByText(Count(text.toLong()))
        }
    }

    @JvmInline
    value class TextsByCounts(val value: List<String>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(counts: List<Count>): TextsByCounts = TextsByCounts(counts.map { "${it.value}" })
        }
    }

    // A constructor beside the primary one.

    @JvmInline
    value class ByParts(val text: String) {
        @JsonCreator
        constructor(parts: List<String>) : this(parts.joinToString(","))
    }

    @JvmInline
    value class Csv(val text: String) {
        @JsonCreator
        constructor(parts: List<String>) : this(parts.joinToString(","))

        @JsonValue
        fun json(): List<String> = text.split(',')
    }

    @JvmInline
    value class Plain @JsonCreator constructor(val text: String)

    data class OfLongByText(val v: LongByText)
    data class OfLongsByText(val v: List<LongByText>)
    data class OfTextByLong(val v: TextByLong)
    data class OfTextByFlag(val v: TextByFlag)
    data class OfFlagByText(val v: FlagByText)
    data class OfLongByInt(val v: LongByInt)
    data class OfBigByLong(val v: BigByLong)
    data class OfDoubleByFloat(val v: DoubleByFloat)
    data class OfDecimalByDouble(val v: DecimalByDouble)
    data class OfDoubleByInt(val v: DoubleByInt)
    data class OfItemByText(val v: ItemByText)
    data class OfItemByName(val v: ItemByName)
    data class OfItemByList(val v: ItemByList)
    data class OfPaymentByText(val v: PaymentByText)
    data class OfTextByItem(val v: TextByItem)
    data class OfTextsByText(val v: TextsByText)
    data class OfLongsByTexts(val v: LongsByTexts)
    data class OfByNameOfTexts(val v: ByNameOfTexts)
    data class OfMaybeByText(val v: MaybeByText)
    data class OfSizeByFit(val v: SizeByFit)
    data class OfCountByText(val v: CountByText)
    data class OfTextsByCounts(val v: TextsByCounts)
    data class OfByParts(val v: ByParts)

    @TestFactory
    fun `a creator that does not read what the value class holds is refused`() = listOf(
        refused(OfLongByText(LongByText(7)), LongByText::class.java, ANOTHER, READ),
        refused(OfLongsByText(listOf(LongByText(7))), LongByText::class.java, ANOTHER, READ),
        refused(OfTextByLong(TextByLong("7")), TextByLong::class.java, ANOTHER, READ),
        refused(OfTextByFlag(TextByFlag("true")), TextByFlag::class.java, ANOTHER, READ),
        refused(OfFlagByText(FlagByText(true)), FlagByText::class.java, ANOTHER, READ),
        refused(OfLongByInt(LongByInt(Long.MAX_VALUE)), LongByInt::class.java, ANOTHER, READ),
        refused(OfBigByLong(BigByLong(BigInteger.TEN.pow(20))), BigByLong::class.java, ANOTHER, READ),
        refused(OfDoubleByFloat(DoubleByFloat(0.1)), DoubleByFloat::class.java, ANOTHER, READ),
        refused(
            OfDecimalByDouble(DecimalByDouble(BigDecimal("0.12345678901234567891"))),
            DecimalByDouble::class.java,
            ANOTHER,
            READ,
        ),
        refused(OfDoubleByInt(DoubleByInt(1.5)), DoubleByInt::class.java, ANOTHER, READ),
        refused(OfItemByText(ItemByText(Item("s"))), ItemByText::class.java, ANOTHER, READ),
        refused(OfItemByName(ItemByName(Item("s"))), ItemByName::class.java, ANOTHER, READ),
        refused(OfItemByList(ItemByList(Item("s"))), ItemByList::class.java, ANOTHER, READ),
        refused(OfPaymentByText(PaymentByText(Card("4111"))), PaymentByText::class.java, ANOTHER, READ),
        refused(OfTextByItem(TextByItem("s")), TextByItem::class.java, ANOTHER, READ),
        refused(OfTextsByText(TextsByText(listOf("a"))), TextsByText::class.java, ANOTHER, READ),
        refused(OfLongsByTexts(LongsByTexts(listOf(7))), LongsByTexts::class.java, ANOTHER, READ),
        refused(OfByNameOfTexts(ByNameOfTexts(mapOf("a" to 7))), ByNameOfTexts::class.java, ANOTHER, READ),
        refused(OfMaybeByText(MaybeByText(Optional.of(7))), MaybeByText::class.java, ANOTHER, READ),
        refused(OfSizeByFit(SizeByFit(Size.LARGE)), SizeByFit::class.java, ANOTHER, READ),
        refused(OfCountByText(CountByText(Count(7))), CountByText::class.java, ANOTHER, READ),
        refused(OfTextsByCounts(TextsByCounts(listOf("7"))), TextsByCounts::class.java, ANOTHER, READ),
        refused(OfByParts(ByParts("a,b")), ByParts::class.java, "read by its @JsonCreator constructor, which", READ),
    ).flatMap { it.tests() }

    // One that reads it, by its own type or by another.

    @JvmInline
    value class IntByLong(val value: Int) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(number: Long): IntByLong = IntByLong(number.toInt())
        }
    }

    @JvmInline
    value class LongByNumber(val value: Long) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(number: Number): LongByNumber = LongByNumber(number.toLong())
        }
    }

    @JvmInline
    value class LongByAny(val value: Long) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(any: Any): LongByAny = LongByAny((any as Number).toLong())
        }
    }

    @JvmInline
    value class LongByMaybe(val value: Long) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(number: Long?): LongByMaybe = LongByMaybe(number ?: 0)
        }
    }

    @JvmInline
    value class LongByInstant(val value: Long) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(time: Instant): LongByInstant = LongByInstant(time.epochSecond)
        }
    }

    @JvmInline
    value class IdByText(val value: UUID) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(text: String): IdByText = IdByText(UUID.fromString(text))
        }
    }

    @JvmInline
    value class TextById(val value: String) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(id: UUID): TextById = TextById("$id")
        }
    }

    @JvmInline
    value class TextBySize(val value: String) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(size: Size): TextBySize = TextBySize(size.name)
        }
    }

    @JvmInline
    value class SizeByText(val value: Size) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(text: String): SizeByText = SizeByText(Size.valueOf(text.uppercase()))
        }
    }

    @JvmInline
    value class TextByReference(val value: String) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(reference: Reference): TextByReference = TextByReference(reference.text)
        }
    }

    @JvmInline
    value class ItemByMap(val value: Item) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(fields: Map<String, String>): ItemByMap = ItemByMap(Item(fields.getValue("sku")))
        }
    }

    @JvmInline
    value class ItemByOther(val value: Item) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(other: SkuOnly): ItemByOther = ItemByOther(Item(other.sku))
        }
    }

    @JvmInline
    value class ItemByOwn(val value: Item) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(own: Own): ItemByOwn = ItemByOwn(Item(own.text.substringAfter(":\"").substringBefore('"')))
        }
    }

    @JvmInline
    value class ListByArray(val value: List<String>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(all: Array<String>): ListByArray = ListByArray(all.toList())
        }
    }

    @JvmInline
    value class PartsByDate(val value: List<Int>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(date: LocalDate): PartsByDate = PartsByDate(listOf(date.year, date.monthValue, date.dayOfMonth))
        }
    }

    @JvmInline
    value class LongByMaybeLong(val value: Long) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(number: Optional<Long>): LongByMaybeLong = LongByMaybeLong(number.get())
        }
    }

    @JvmInline
    value class CountsByNumbers(val value: List<Count>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(numbers: List<Long>): CountsByNumbers = CountsByNumbers(numbers.map(::Count))
        }
    }

    @JvmInline
    value class NumbersByCounts(val value: List<Long>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(counts: List<Count>): NumbersByCounts = NumbersByCounts(counts.map { it.value })
        }
    }

    /** It holds itself, and its creator takes the same in another container. */
    @JvmInline
    value class Tree(val value: List<Tree>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(children: Collection<Tree>): Tree = Tree(children.toList())
        }
    }

    /** Written as its serializer says, which its creator takes. */
    @JvmInline
    @JsonSerialize(using = ToStringSerializer::class)
    value class WrittenAsText(val value: Long) {
        override fun toString(): String = "$value"

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(text: String): WrittenAsText = WrittenAsText(text.toLong())
        }
    }

    data class OfIntByLong(val v: IntByLong)
    data class OfLongByNumber(val v: LongByNumber)
    data class OfLongByAny(val v: LongByAny)
    data class OfLongByMaybe(val v: LongByMaybe)
    data class OfLongByInstant(val v: LongByInstant)
    data class OfIdByText(val v: IdByText)
    data class OfTextById(val v: TextById)
    data class OfTextBySize(val v: TextBySize)
    data class OfSizeByText(val v: SizeByText)
    data class OfTextByReference(val v: TextByReference)
    data class OfItemByMap(val v: ItemByMap)
    data class OfItemByOther(val v: ItemByOther)
    data class OfItemByOwn(val v: ItemByOwn)
    data class OfListByArray(val v: ListByArray)
    data class OfPartsByDate(val v: PartsByDate)
    data class OfLongByMaybeLong(val v: LongByMaybeLong)
    data class OfCountsByNumbers(val v: CountsByNumbers)
    data class OfNumbersByCounts(val v: NumbersByCounts)
    data class OfTree(val v: Tree)
    data class OfWrittenAsText(val v: WrittenAsText)
    data class OfCsv(val v: Csv)
    data class OfPlain(val v: Plain)

    @TestFactory
    fun `a creator that reads what the value class holds builds`() = listOf(
        kept(OfIntByLong(IntByLong(7))),
        kept(OfLongByNumber(LongByNumber(Long.MAX_VALUE))),
        kept(OfLongByAny(LongByAny(Long.MAX_VALUE))),
        kept(OfLongByMaybe(LongByMaybe(Long.MAX_VALUE))),
        kept(OfLongByInstant(LongByInstant(7))),
        kept(OfIdByText(IdByText(UUID(1, 2)))),
        kept(OfTextById(TextById("${UUID(1, 2)}"))),
        kept(OfTextBySize(TextBySize("SMALL"))),
        kept(OfSizeByText(SizeByText(Size.LARGE))),
        kept(OfTextByReference(TextByReference("ref-1"))),
        kept(OfItemByMap(ItemByMap(Item("s")))),
        kept(OfItemByOther(ItemByOther(Item("s")))),
        kept(OfItemByOwn(ItemByOwn(Item("s")))),
        kept(OfListByArray(ListByArray(listOf("a")))),
        kept(OfPartsByDate(PartsByDate(listOf(2026, 12, 24)))),
        kept(OfLongByMaybeLong(LongByMaybeLong(7))),
        kept(OfCountsByNumbers(CountsByNumbers(listOf(Count(7)))), Count::class.java),
        kept(OfNumbersByCounts(NumbersByCounts(listOf(7)))),
        kept(OfTree(Tree(listOf(Tree(emptyList())))), Tree::class.java),
        kept(OfWrittenAsText(WrittenAsText(7))),
        kept(OfCsv(Csv("a,b")), Csv::class.java),
        kept(OfPlain(Plain("a"))),
    ).flatMap { it.tests() }

    // Which one is asked.

    @JvmInline
    value class ByTwo(val value: List<String>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun ofList(all: List<String>): ByTwo = ByTwo(all.sorted())

            @JvmStatic
            @JsonCreator
            fun ofSet(all: Set<String>): ByTwo = ByTwo(all.toList())
        }
    }

    /** A constructor and a function are two as well. */
    @JvmInline
    value class ByConstructorToo @JsonCreator constructor(val value: Long) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(text: String): ByConstructorToo = ByConstructorToo(text.toLong())
        }
    }

    /** One of the two takes the parts of what it holds. */
    @JvmInline
    value class ByParameters(val value: Item) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(item: Item): ByParameters = ByParameters(item)

            @JvmStatic
            @JsonCreator
            fun ofParts(@JsonProperty("sku") sku: String, @JsonProperty("size") size: Int): ByParameters =
                ByParameters(Item("$sku-$size"))
        }
    }

    @JvmInline
    value class ByOneOfTwo(val value: List<String>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun ofList(all: List<String>): ByOneOfTwo = ByOneOfTwo(all)

            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DISABLED)
            fun ofText(all: String): ByOneOfTwo = ByOneOfTwo(all.split(','))
        }
    }

    @JvmInline
    value class Made<T>(val value: List<T>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun <T> of(all: List<T>): Made<T> = Made(all)
        }
    }

    /** Its creator's type parameter has another name than its own. */
    @JvmInline
    value class MadeOfAnother<T>(val value: List<T>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun <U> of(all: List<U>): MadeOfAnother<U> = MadeOfAnother(all)
        }
    }

    /** Its creator's type parameters have the names of its own, each the other's. */
    @JvmInline
    value class Swapped<A, B>(val value: Pair<A, B>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun <B, A> of(pair: Pair<B, A>): Swapped<B, A> = Swapped(pair)
        }
    }

    /** It has no type parameter for its creator's to be. */
    @JvmInline
    value class Sizes(val value: List<Size>) {
        companion object {
            @Suppress("UNCHECKED_CAST")
            @JvmStatic
            @JsonCreator
            fun <T> of(all: Array<List<T>>): Sizes = Sizes(all.single() as List<Size>)
        }

        @JsonValue
        fun json(): List<List<Size>> = listOf(value)
    }

    data class OfByTwo(val v: ByTwo)
    data class OfByConstructorToo(val v: ByConstructorToo)
    data class OfByParameters(val v: ByParameters)
    data class OfByOneOfTwo(val v: ByOneOfTwo)
    data class OfMade(val v: List<Made<Item>>)
    data class OfMadeOfAnother(val v: List<MadeOfAnother<Item>>)
    data class OfSwapped(val v: List<Swapped<Item, String>>)
    data class OfSizes(val v: Sizes)

    @TestFactory
    fun `one of two creators, or of a type of its own, is refused whatever it would read`() = listOf(
        refused(
            OfByTwo(ByTwo(listOf("b", "a"))),
            ByTwo::class.java,
            "has 2 @JsonCreators, ofList(), ofSet()",
            READ,
            isRead = true,
        ),
        refused(
            OfByConstructorToo(ByConstructorToo(7)),
            ByConstructorToo::class.java,
            "has 2 @JsonCreators, constructor, of()",
            READ,
            // The Kotlin module asks the one that the JVM lists first, which differs from one run to the next.
            isRead = null,
        ),
        refused(
            OfByParameters(ByParameters(Item("s"))),
            ByParameters::class.java,
            "has a @JsonCreator of other than one parameter",
            READ,
            isRead = true,
        ),
        refused(
            OfMadeOfAnother(listOf(MadeOfAnother(listOf(Item("s"))))),
            MadeOfAnother::class.java,
            "whose type parameter U Jackson knows nothing of",
            READ,
            isRead = true,
        ),
        refused(
            OfSwapped(listOf(Swapped(Item("s") to "a"))),
            Swapped::class.java,
            "whose type parameter B Jackson knows nothing of",
            READ,
        ),
        refused(OfSizes(Sizes(listOf(Size.SMALL))), Sizes::class.java, "whose type parameter T Jackson knows", READ),
        kept(OfByOneOfTwo(ByOneOfTwo(listOf("a")))),
        kept(OfMade(listOf(Made(listOf(Item("s"))))), Made::class.java),
    ).flatMap { it.tests() }

    // Assigned in a class's body, where none is asked.

    class OfBodyParts {
        var v: ByParts = ByParts("none")
    }

    class OfBodyPlain {
        var v: Plain = Plain("none")
    }

    @TestFactory
    fun `only the primary constructor makes what a setter does, another is not asked there`() = listOf(
        refused(
            OfBodyParts().also { it.v = ByParts("a,b") },
            ByParts::class.java,
            "take it by the constructor",
            READ,
            isRead = true,
        ),
        kept(OfBodyPlain().also { it.v = Plain("a") }),
    ).flatMap { it.tests() }

    private companion object {
        const val ANOTHER = "and does not read every such value"
    }
}
