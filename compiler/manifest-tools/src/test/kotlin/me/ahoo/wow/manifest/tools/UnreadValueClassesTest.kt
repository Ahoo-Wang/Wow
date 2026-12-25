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
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.ValueClassPayloads.ANY_OBJECT
import me.ahoo.wow.manifest.tools.ValueClassPayloads.NOT_OVERRIDABLE
import me.ahoo.wow.manifest.tools.ValueClassPayloads.outcomeOf
import me.ahoo.wow.manifest.tools.ValueClassPayloads.requireReadBack
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.ser.std.StdSerializer
import tools.jackson.databind.util.StdConverter
import java.util.Optional

/**
 * The value classes that Wow's JSON writes and never reads back as the same value, or writes without the type id of
 * what they hold, whatever their type arguments are (#11049): the Manifest's generation refuses each, on every payload
 * that is read, and no schema override lets it through. Beside each stands the like of it that does read back, which
 * builds. A type argument the JVM does not keep is [ErasedValueClassesTest]'s.
 */
class UnreadValueClassesTest {
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Payment

    @JsonTypeName("card")
    data class Card(val number: String? = null) : Payment

    data class Item(val sku: String)

    enum class Slot { FIRST }

    @JvmInline
    value class Tender(val payment: Payment)

    @JvmInline
    value class Box<T>(val value: T)

    @JvmInline
    value class Values<T>(val values: List<T>)

    data class Page<T>(val head: T)

    // A value class that is a subtype.

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Medium

    @JvmInline
    @JsonTypeName("text")
    value class TextMedium(val text: String) : Medium

    @JvmInline
    @JsonTypeName("count")
    value class CountMedium(val count: Long) : Medium

    @JvmInline
    @JsonTypeName("slot")
    value class SlotMedium(val slot: Slot) : Medium

    @JvmInline
    @JsonTypeName("any")
    value class AnyMedium(val value: Any) : Medium

    @JvmInline
    @JsonTypeName("maybe")
    value class MaybeMedium(val text: Optional<String>) : Medium

    @JvmInline
    @JsonTypeName("payment")
    value class PaymentMedium(val payment: Payment) : Medium

    @JvmInline
    @JsonTypeName("tender")
    value class TenderMedium(val tender: Tender) : Medium

    @JvmInline
    @JsonTypeName("item")
    value class ItemMedium(val item: Item) : Medium

    @JvmInline
    @JsonTypeName("items")
    value class ItemsMedium(val items: List<Item>) : Medium

    @JvmInline
    @JsonTypeName("maybeItem")
    value class MaybeItemMedium(val item: Optional<Item>) : Medium

    /** One interface for each subtype held, so that a refusal names the one of its row. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.DEDUCTION)
    sealed interface Deduced

    @JvmInline
    value class DeducedItem(val item: Item) : Deduced
    data class DeducedPaper(val pages: Int) : Deduced

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "sku")
    sealed interface Existing

    @JvmInline
    @JsonTypeName("item")
    value class ExistingItem(val item: Item) : Existing

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "outcome")
    sealed interface Outcome<out T>

    @JvmInline
    @JsonTypeName("ok")
    value class Ok<T>(val value: T) : Outcome<T>

    @JvmInline
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonTypeName("own")
    value class Typed(val item: Item)

    /** It turns off the type id that it would inherit. */
    @JvmInline
    @JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
    value class Untyped(val text: String) : Medium

    // One written as its function says.

    @JvmInline
    value class Code(val text: String) {
        @JsonValue
        fun json(): String = "c-$text"
    }

    @JvmInline
    value class ReadCode(val text: String) {
        @JsonValue
        fun json(): String = "c-$text"

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: String): ReadCode = ReadCode(json.removePrefix("c-"))
        }
    }

    @JvmInline
    value class UnreadCode(val text: String) {
        @JsonValue
        fun json(): String = "c-$text"

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DISABLED)
            fun of(json: String): UnreadCode = UnreadCode(json.removePrefix("c-"))
        }
    }

    class OwnCodeReader : StdDeserializer<OwnCode>(OwnCode::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): OwnCode =
            OwnCode(p.string.removePrefix("c-"))
    }

    @JvmInline
    @JsonDeserialize(using = OwnCodeReader::class)
    value class OwnCode(val text: String) {
        @JsonValue
        fun json(): String = "c-$text"
    }

    // One whose property puts a type id beside it.

    interface Bare

    @JsonTypeName("bare")
    data class BareCard(val number: String) : Bare

    @JvmInline
    value class BareTender(val bare: Bare)

    // A generic one that its author reads and writes.

    class OwnBoxWriter : StdSerializer<OwnBox<*>>(OwnBox::class.java) {
        override fun serialize(value: OwnBox<*>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString((value.value as Item).sku)
        }
    }

    class OwnBoxReader : StdDeserializer<OwnBox<*>>(OwnBox::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): OwnBox<*> = OwnBox(Item(p.string))
    }

    @JvmInline
    @JsonSerialize(using = OwnBoxWriter::class)
    @JsonDeserialize(using = OwnBoxReader::class)
    value class OwnBox<T>(val value: T)

    class TextOfBox : StdConverter<ConvertedBox<*>, String>() {
        override fun convert(value: ConvertedBox<*>): String = (value.value as Item).sku
    }

    class BoxOfText : StdConverter<String, ConvertedBox<*>>() {
        override fun convert(value: String): ConvertedBox<*> = ConvertedBox(Item(value))
    }

    @JvmInline
    @JsonSerialize(converter = TextOfBox::class)
    @JsonDeserialize(converter = BoxOfText::class)
    value class ConvertedBox<T>(val value: T)

    /** Its creator says what it holds, whatever its type argument is. */
    @JvmInline
    value class ItemBox<T>(val value: T) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(item: Item): ItemBox<Item> = ItemBox(item)
        }
    }

    /** Its creator's type parameter says no more than its own does. */
    @JvmInline
    value class MadeValues<T>(val values: List<T>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun <T> of(values: List<T>): MadeValues<T> = MadeValues(values)
        }
    }

    // One bounded by a polymorphic type, whose subtype has a type argument of its own.

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "answer")
    sealed interface Answer<out T>

    @JsonTypeName("given")
    data class Given<T>(val value: T) : Answer<T>

    @JvmInline
    value class BoundAnswer<T : Answer<*>>(val value: T)

    /** Its creator takes the parts of what it holds. */
    @JvmInline
    value class ItemByParts(val item: Item) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(@JsonProperty("sku") sku: String, @JsonProperty("size") size: Int): ItemByParts =
                ItemByParts(Item("$sku-$size"))
        }
    }

    // The same by a property's own serializer and deserializer.

    class ItemBoxWriter : StdSerializer<Box<*>>(Box::class.java) {
        override fun serialize(value: Box<*>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString((value.value as Item).sku)
        }
    }

    class ItemBoxReader : StdDeserializer<Box<*>>(Box::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Box<*> = Box(Item(p.string))
    }

    data class OfWrittenAndReadBox(
        @get:JsonSerialize(using = ItemBoxWriter::class)
        @field:JsonDeserialize(using = ItemBoxReader::class)
        val v: Box<Item>,
    )

    // What holds them.
    data class OfMedium(val v: Medium)
    data class OfText(val v: List<OfTextOnly>)
    data class OfTextOnly(val v: TextFamily)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(FamilyText::class, name = "text"))
    interface TextFamily

    @JvmInline
    value class FamilyText(val text: String) : TextFamily

    data class OfItself(val v: ItemMedium)
    data class OfNullableItself(val v: ItemMedium?)
    data class OfTyped(val v: Typed)
    data class OfTypedList(val v: List<Typed>)
    data class OfDeduced(val v: Deduced)
    data class OfExisting(val v: Existing)
    data class OfTextOutcome(val v: Outcome<String>)
    data class OfPaymentOutcome(val v: Outcome<Payment>)
    data class OfItemOutcome(val v: Outcome<Item>)
    data class OfCode(val v: Code)
    data class OfNullableCode(val v: Code?)
    data class OfCodes(val v: Map<String, List<Code>>)
    data class OfUnreadCode(val v: UnreadCode)
    data class OfReadCode(val v: ReadCode, val all: List<ReadCode>)
    data class OfOwnCode(val v: OwnCode, val all: List<OwnCode>)
    data class OfOwnBox(val v: OwnBox<Item>)
    data class OfItemByParts(val v: ItemByParts)
    data class OfItemsByParts(val v: List<ItemByParts>)
    data class OfConvertedBox(val v: ConvertedBox<Item>)
    data class OfItemBox(val v: ItemBox<Item>)
    data class OfMadeValues(val v: MadeValues<Item>)
    data class OfOutside(
        @get:JsonTypeInfo(
            use = JsonTypeInfo.Id.NAME,
            include = JsonTypeInfo.As.EXTERNAL_PROPERTY,
            property = "kind",
        )
        @get:JsonSubTypes(JsonSubTypes.Type(BareCard::class, name = "bare"))
        val v: BareTender,
    )

    class OfComputedCode(val id: String) {
        val v: Code get() = Code(id)
    }

    // What is only written.
    class OfComputedBox(val id: String) {
        val v: Box<Payment> get() = Box(Card(id))
    }

    class OfComputedSubtypeBox(val id: String) {
        val v: Box<Card> get() = Box(Card(id))
    }

    class OfComputedValues(val id: String) {
        val v: Values<Payment> get() = Values(listOf(Card(id)))
    }

    class OfComputedPage(val id: String) {
        val v: Box<Page<Payment>> get() = Box(Page(Card(id)))
    }

    class OfComputedNested(val id: String) {
        val v: Box<Values<Payment>> get() = Box(Values(listOf(Card(id))))
    }

    class OfComputedAnswer(val id: String) {
        val v: BoundAnswer<Given<Payment>> get() = BoundAnswer(Given(Card(id)))
    }

    class OfComputedItself(val id: String) {
        val v: ItemMedium get() = ItemMedium(Item(id))
    }

    class OfComputedItem(val id: String) {
        val v: Box<Item> get() = Box(Item(id))
    }

    class OfComputedTender(val id: String) {
        val v: Box<Tender> get() = Box(Tender(Card(id)))
    }

    /** A [type] of whose [member] the value class [of] is refused: [owner] holds it. */
    private class Refused(
        val type: Class<*>,
        val of: Class<*>,
        val owner: Class<*> = type,
        val payloads: List<ValueClassPayload> = ValueClassPayload.entries,
        val member: String = "v",
    )

    private val read = ValueClassPayload.entries - ValueClassPayload.RESPONSE

    private val refused = listOf(
        // Each of a medium's subtypes that has no place for its type id.
        Refused(OfMedium::class.java, TextMedium::class.java),
        Refused(OfMedium::class.java, CountMedium::class.java),
        Refused(OfMedium::class.java, SlotMedium::class.java),
        Refused(OfMedium::class.java, AnyMedium::class.java),
        Refused(OfMedium::class.java, MaybeMedium::class.java),
        // Written as a bare null when it is empty.
        Refused(OfMedium::class.java, MaybeItemMedium::class.java),
        Refused(OfMedium::class.java, PaymentMedium::class.java),
        Refused(OfMedium::class.java, TenderMedium::class.java),
        Refused(OfText::class.java, FamilyText::class.java, owner = OfTextOnly::class.java),
        Refused(OfDeduced::class.java, DeducedItem::class.java),
        Refused(OfExisting::class.java, ExistingItem::class.java),
        Refused(OfTextOutcome::class.java, Ok::class.java),
        Refused(OfPaymentOutcome::class.java, Ok::class.java),
        Refused(OfItself::class.java, ItemMedium::class.java),
        Refused(OfNullableItself::class.java, ItemMedium::class.java),
        Refused(OfComputedItself::class.java, ItemMedium::class.java),
        Refused(OfTyped::class.java, Typed::class.java),
        Refused(OfTypedList::class.java, Typed::class.java),
        // Written well, and so no matter to who only reads the answer.
        Refused(OfCode::class.java, Code::class.java, payloads = read),
        Refused(OfNullableCode::class.java, Code::class.java, payloads = read),
        Refused(OfCodes::class.java, Code::class.java, payloads = read),
        Refused(OfUnreadCode::class.java, UnreadCode::class.java, payloads = read),
        Refused(OfOutside::class.java, BareTender::class.java, payloads = read),
        Refused(OfItemByParts::class.java, ItemByParts::class.java, payloads = read),
        Refused(OfItemsByParts::class.java, ItemByParts::class.java, payloads = read),
        Refused(OfMadeValues::class.java, MadeValues::class.java),
        // Only written, without the type id.
        Refused(OfComputedBox::class.java, Box::class.java),
        Refused(OfComputedSubtypeBox::class.java, Box::class.java),
        Refused(OfComputedValues::class.java, Values::class.java),
        Refused(OfComputedPage::class.java, Box::class.java),
        Refused(OfComputedNested::class.java, Box::class.java),
        Refused(OfComputedAnswer::class.java, BoundAnswer::class.java),
    )

    @TestFactory
    fun `a value class that does not read back as it was written is refused, whatever schema is declared`() =
        refused.flatMap { row ->
            val place = "${row.owner.name}#${row.member}"
            row.payloads.map { payload ->
                val name = "${row.type.simpleName}, ${row.of.simpleName}, ${payload.name.lowercase()}"
                DynamicTest.dynamicTest(name) {
                    listOf(emptyMap(), mapOf(row.of.name to ANY_OBJECT), mapOf(place to ANY_OBJECT)).forEach {
                        outcomeOf(row.type, payload, it).orEmpty().assert().describedAs("$it")
                            .contains("$place, a ${row.of.name}", NOT_OVERRIDABLE)
                    }
                }
            }
        }

    /** A [type] that builds once each of [declared] has a schema, and the [value] of it that reads back, if any. */
    private class Kept(val type: Class<*>, val value: Any?, vararg val declared: Class<*>) {
        constructor(value: Any, vararg declared: Class<*>) : this(value.javaClass, value, *declared)
    }

    @TestFactory
    fun `its like that reads back builds`() = listOf(
        Kept(OfItemOutcome(Ok(Item("s"))), Ok::class.java),
        Kept(OfReadCode(ReadCode("a"), listOf(ReadCode("b"))), ReadCode::class.java),
        Kept(OfOwnCode(OwnCode("a"), listOf(OwnCode("b"))), OwnCode::class.java),
        Kept(OfOwnBox(OwnBox(Item("s"))), OwnBox::class.java),
        Kept(OfConvertedBox(ConvertedBox(Item("s"))), ConvertedBox::class.java),
        Kept(OfItemBox(ItemBox(Item("s"))), ItemBox::class.java),
        // Only written, and whole: a computed value is not read back.
        Kept(OfComputedCode::class.java, null),
        Kept(OfComputedItem::class.java, null, Box::class.java),
        Kept(OfComputedTender::class.java, null, Box::class.java),
    ).flatMap { row ->
        val overrides = row.declared.associate { it.name to ANY_OBJECT }
        ValueClassPayload.entries.map { payload ->
            DynamicTest.dynamicTest("${row.type.simpleName}, ${payload.name.lowercase()}") {
                outcomeOf(row.type, payload, overrides).assert().describedAs("refused").isNull()
            }
        } + listOfNotNull(row.value).map { value ->
            DynamicTest.dynamicTest("${row.type.simpleName}, read back") { requireReadBack(value) }
        }
    }

    @TestFactory
    fun `a property that says itself how its value class is written and read builds`() =
        ValueClassPayload.entries.map { payload ->
            DynamicTest.dynamicTest(payload.name.lowercase()) {
                val overrides = mapOf("${OfWrittenAndReadBox::class.java.name}#v" to """{"type":"string"}""")
                outcomeOf(OfWrittenAndReadBox::class.java, payload, overrides).assert().describedAs("refused").isNull()
            }
        } + DynamicTest.dynamicTest("read back") { requireReadBack(OfWrittenAndReadBox(Box(Item("s")))) }

    @Test
    fun `a subtype over an object or an array is not refused beside those that are`() {
        val refusal = outcomeOf(OfMedium::class.java, ValueClassPayload.STATE).orEmpty()
        listOf(ItemMedium::class.java, ItemsMedium::class.java)
            .forEach { refusal.assert().doesNotContain(it.name) }
        // What it is a subtype of reads it by the type id that it turns off.
        refusal.assert().contains(Untyped::class.java.name)
        listOf(
            OfMedium(ItemMedium(Item("s"))),
            OfMedium(ItemsMedium(listOf(Item("s")))),
        ).forEach(::requireReadBack)
    }

    @Test
    fun `the refusal says why, and to hold the wrapped type itself`() {
        val code = Code::class.java.name
        outcomeOf(OfCode::class.java, ValueClassPayload.STATE).assert().isEqualTo(
            "Value classes that Wow's JSON writes and does not read back as the same value, or writes without the " +
                "type id of what they hold: ${OfCode::class.java.name}#v, a $code, is written as its @JsonValue " +
                "function json() says and read as what it holds, since it has no @JsonCreator and no " +
                "@JsonDeserialize. Hold the wrapped type itself instead of the value class, or a value class that " +
                "names the type (value class Boxed(val value: Item), not Box<Item>); no schema override lets it " +
                "through.",
        )
        outcomeOf(OfComputedBox::class.java, ValueClassPayload.RESPONSE).assert().isNotNull().contains(
            "${OfComputedBox::class.java.name}#v, a ${Box::class.java.name}<${Payment::class.java.name}>, of whose " +
                "${Payment::class.java.name} in ${Box::class.java.name} the JVM keeps a java.lang.Object.",
        )
    }
}
