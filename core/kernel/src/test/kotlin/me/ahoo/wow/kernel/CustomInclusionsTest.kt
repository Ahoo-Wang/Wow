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

package me.ahoo.wow.kernel

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonAppend
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer
import tools.jackson.databind.util.StdConverter
import java.math.BigDecimal
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

/** Which values a filter (`@JsonInclude(CUSTOM)`) leaves out of the JSON are refused before a commit writes it. */
class CustomInclusionsTest {
    enum class Role { UNKNOWN, BUYER, SELLER }

    /** Leaves [Role.UNKNOWN] out. */
    internal class UnknownRole {
        override fun equals(other: Any?): Boolean = other == Role.UNKNOWN
        override fun hashCode(): Int = 0
    }

    /** Leaves a zero out, whatever its scale. */
    internal class Zero {
        override fun equals(other: Any?): Boolean = other is BigDecimal && other.signum() == 0
        override fun hashCode(): Int = 0
    }

    /** Leaves the text `none` out. */
    internal class NoneText {
        override fun equals(other: Any?): Boolean = other == "none"
        override fun hashCode(): Int = 0
    }

    /** Leaves `linkedMapOf("a" to 1, "b" to 2)` out. */
    internal class DefaultMapFilter {
        override fun equals(other: Any?): Boolean = other == mapOf("a" to 1, "b" to 2)
        override fun hashCode(): Int = 0
    }

    /** Leaves `setOf(Role.BUYER, Role.SELLER)` out. */
    internal class DefaultSetFilter {
        override fun equals(other: Any?): Boolean = other == setOf(Role.BUYER, Role.SELLER)
        override fun hashCode(): Int = 0
    }

    data class NamedNone(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = NoneText::class)
        val label: String = "some",
    )

    data class DefaultMapHolder(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = DefaultMapFilter::class)
        val entries: Map<String, Int> = linkedMapOf("a" to 1, "b" to 2),
    )

    data class DefaultSetHolder(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = DefaultSetFilter::class)
        val roles: Set<Role> = linkedSetOf(Role.BUYER, Role.SELLER),
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Envelope<T>
    data class Wrap<T>(val item: T) : Envelope<T>
    data class InGenericEnvelope(val envelope: Envelope<Lossy>)

    class ThrowingAnyEntries {
        @JsonAnyGetter
        fun entries(): Map<String, NamedNone> = error("unreadable any-getter")
    }

    class OpenAnyEntries {
        private val backing: MutableMap<String, NamedNone> = linkedMapOf()

        @JsonAnyGetter
        fun entries(): Map<String, NamedNone> = backing

        @com.fasterxml.jackson.annotation.JsonAnySetter
        fun put(key: String, value: NamedNone) {
            backing[key] = value
        }
    }

    class PreservingParent private constructor(val child: ChildOnlyUnreadable) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun create(child: Map<String, Any?>): PreservingParent =
                PreservingParent(ChildOnlyUnreadable.of(if ("role" in child) Role.BUYER else Role.UNKNOWN))
        }
    }

    interface ListedItem
    data class ListedNamed(val inner: NamedNone) : ListedItem
    data class ListedContainer(
        @get:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @get:JsonSubTypes(JsonSubTypes.Type(ListedNamed::class, name = "named"))
        val items: List<ListedItem>,
        @get:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @get:JsonSubTypes(JsonSubTypes.Type(ListedNamed::class, name = "named"))
        val byKey: Map<String, ListedItem> = emptyMap(),
    )

    /** Its filter leaves out what its class gives on construction. */
    data class Kept(
        val id: String,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
        val role: Role = Role.UNKNOWN,
    )

    /** Its filter leaves out another value than that. */
    data class Lossy(
        val id: String,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
        val role: Role = Role.BUYER,
    )

    /** Its own `equals` passes over the role it loses. */
    class Passing(
        val id: String,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
        val role: Role = Role.BUYER,
    ) {
        override fun equals(other: Any?): Boolean = other is Passing && other.id == id
        override fun hashCode(): Int = id.hashCode()
    }

    @JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
    data class ClassLevelFiltered(val role: Role = Role.BUYER)

    class TwoJsonValues {
        @get:JsonValue
        val first: String = "a"

        @get:JsonValue
        val second: String = "b"
    }

    @JsonSerialize(converter = LossyToText::class)
    data class ClassConverted(val id: String)

    @JvmInline
    value class InlineWithJsonValue(val id: String) {
        @JsonValue
        fun render(): String = id
    }

    class DomainList : ArrayList<String>()

    @JsonAppend(attrs = [JsonAppend.Attr(value = "src")])
    data class OnlyAppended(val id: String)
    data class OnlyConverted(@get:JsonSerialize(converter = LossyToText::class) val line: Lossy)
    data class OnlyContentSer(@get:JsonSerialize(contentUsing = ToStringSerializer::class) val lines: List<Lossy>)
    data class OnlyContentConv(@get:JsonSerialize(contentConverter = LossyToText::class) val lines: List<Lossy>)
    data class WithNonNull(
        @get:JsonInclude(JsonInclude.Include.NON_NULL) val note: String? = null,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class) val role: Role = Role.BUYER,
    )
    data class BothNoFilter(
        @get:JsonInclude(value = JsonInclude.Include.CUSTOM, content = JsonInclude.Include.CUSTOM)
        val notes: Map<String, String?> = emptyMap(),
    )

    sealed class ConcreteSealed(val id: String) {
        class Leaf(id: String) : ConcreteSealed(id)
    }

    data class InConcreteSealed(val item: ConcreteSealed)

    /** What its filter leaves out is required by the class: nothing stands for it when the JSON has none. */
    data class Required(
        val id: String,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
        val role: Role,
    )

    data class Nested(val line: Lossy)
    data class Listed(val lines: List<Lossy>)
    data class Mapped(val byName: Map<String, Lossy>)
    data class Arrayed(val lines: Array<Lossy>) {
        override fun equals(other: Any?): Boolean = other is Arrayed && lines.contentEquals(other.lines)
        override fun hashCode(): Int = lines.contentHashCode()
    }
    data class Paired(val pair: Pair<String, Lossy>)
    data class Boxed<T>(val value: T)
    data class Generic(val box: Boxed<Lossy>)

    @JvmInline
    value class Lines(val all: List<Lossy>) {
        companion object {
            val EMPTY = Lines(emptyList())
        }
    }
    data class InValueClass(val lines: Lines)
    data class InBoxedValueClass(val lines: List<Lines>)

    class AsValue(@get:JsonValue val line: Lossy)
    data class InJsonValue(val value: AsValue)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Payment
    data class Cash(val amount: Long) : Payment
    data class Card(val line: Lossy) : Payment
    data class Paid(val payment: Payment)

    data class Priced(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = Zero::class)
        val price: BigDecimal = BigDecimal.ZERO,
    )

    data class Notes(
        @get:JsonInclude(content = JsonInclude.Include.CUSTOM, contentFilter = NoneText::class)
        val byName: Map<String, String> = emptyMap(),
    )

    /** No filter class: Jackson leaves each null out. */
    data class NullNotes(
        @get:JsonInclude(content = JsonInclude.Include.CUSTOM)
        val byName: Map<String, String?> = emptyMap(),
    )

    /** A getter alone, which every read computes again. */
    data class Computed(val id: String) {
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
        val role: Role get() = Role.UNKNOWN
    }

    /** Refers back to itself, so its JSON is never written. */
    class Endless(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
        val role: Role = Role.BUYER,
    ) {
        var next: Endless? = null
    }

    class Late {
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
        lateinit var role: Role
    }

    interface Party
    data class Unlisted(val party: Party?)
    data class Plain(
        val id: String,
        val lines: List<String>,
        val tree: Plain?,
        val price: BigDecimal,
        val node: JsonNode? = null,
        val ref: AggregateRef? = null,
    )

    sealed interface FreeChoice
    data class FreeText(val text: String) : FreeChoice
    data class FreeNumbers(val numbers: List<Int>, val next: FreeChoice?) : FreeChoice

    @JvmInline
    value class FreeTexts(val all: List<String>)

    class FreeValue(@get:JsonValue val text: String)

    /** Each shape whose types tell that it holds no filter: a sealed type, a value class, one written as its value. */
    data class InFreeShapes(
        val choice: FreeChoice,
        val texts: FreeTexts,
        val value: FreeValue,
        val byName: Map<String, Pair<Role, Long>>,
        val maybe: Optional<String>,
    )
    data class InOptional(val line: Optional<Lossy>)
    data class InAtomic(val line: AtomicReference<Lossy>)
    data class NullUnfilteredValue(@get:JsonInclude(JsonInclude.Include.CUSTOM) val note: String? = "keep")
    class LossyToText : StdConverter<Lossy, String>() {
        override fun convert(value: Lossy): String = value.id
    }
    data class OwnSerializer(
        @get:JsonSerialize(using = ToStringSerializer::class)
        val line: Lossy,
        @get:JsonSerialize(converter = LossyToText::class)
        val converted: Lossy = Lossy("a"),
        @get:JsonSerialize(contentUsing = ToStringSerializer::class)
        val listed: List<Lossy> = emptyList(),
        @get:JsonSerialize(contentConverter = LossyToText::class)
        val convertedList: List<Lossy> = emptyList(),
    )
    class MissingCtorSerializer(val tag: String) : ValueSerializer<Any>() {
        override fun serialize(value: Any, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(tag)
        }
    }

    @JsonSerialize(using = MissingCtorSerializer::class)
    class BrokenSerializer(val id: String)

    @JsonAppend(attrs = [JsonAppend.Attr(value = "source")])
    class OpenAndAppended(val line: Lossy) {
        @JsonAnyGetter
        val extra: Map<String, String> = emptyMap()
    }
    data class NullableNotes(
        @get:JsonInclude(content = JsonInclude.Include.CUSTOM, contentFilter = NoneText::class)
        val byName: Map<String, String>? = null,
    )
    interface BaseBox<T>
    class IntBox(val line: Lossy) : BaseBox<Int>
    data class WithBaseBox(
        @get:JsonSubTypes(JsonSubTypes.Type(IntBox::class))
        val box: BaseBox<String>,
    )
    class FieldOnly(
        @field:com.fasterxml.jackson.annotation.JsonProperty("raw")
        private val raw: String,
        val line: Lossy,
    ) {
        fun touch(): String = raw
    }
    class ChildOnlyUnreadable private constructor(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
        val role: Role,
    ) {
        companion object {
            fun of(role: Role): ChildOnlyUnreadable = ChildOnlyUnreadable(role)
        }
    }
    class ReadableParent private constructor(val child: ChildOnlyUnreadable) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun create(child: Map<String, Any?>): ReadableParent =
                ReadableParent(ChildOnlyUnreadable.of(if (child.isEmpty()) Role.BUYER else Role.SELLER))
        }
    }
    data class UnreadableParent(val child: ChildOnlyUnreadable)
    interface OpenItem
    data class LossyOpenItem(val line: Lossy) : OpenItem
    data class PropertyListed(
        @get:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @get:JsonSubTypes(JsonSubTypes.Type(LossyOpenItem::class, name = "lossy"))
        val item: OpenItem,
    )
    class ThrowingGetter {
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
        var role: Role
            get() = error("unreadable getter")
            set(_) = Unit
    }
    class UnreadableSub(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
        val role: Role = Role.UNKNOWN,
    ) {
        init {
            require(role != Role.BUYER) { "not buyer" }
        }
    }
    data class UnreadableRoot(val sub: UnreadableSub)
    class CyclicNode(val id: String) {
        var next: CyclicNode? = null
        val derived: String by lazy { id }
    }

    private val inclusions = CustomInclusions(StateJson.mapper)

    private fun refusal(value: Any): String =
        assertThrows<Misuse.State> { inclusions.requireHeld(value) }.message.orEmpty()

    @Test
    fun `a value a filter leaves out and the class gives back should pass, and any other be written`() {
        Role.entries.forEach { inclusions.requireHeld(Kept("a", it)) }
        inclusions.requireHeld(Lossy("a"))
        inclusions.requireHeld(Lossy("a", Role.SELLER))
    }

    @Test
    fun `a value a filter leaves out and the class does not give back should be refused, named by its place alone`() {
        val message = refusal(Lossy("customer-7", Role.UNKNOWN))
        message.assert().contains("${Lossy::class.java.name}#role", UnknownRole::class.java.name)
        message.assert().doesNotContain("customer-7", "UNKNOWN", "BUYER")
        refusal(Required("a", Role.UNKNOWN)).assert().contains("${Required::class.java.name}#role")
    }

    @Test
    fun `an equals that passes over a member should hide no loss`() {
        Passing("a", Role.UNKNOWN).assert().isEqualTo(Passing("a"))
        refusal(Passing("a", Role.UNKNOWN)).assert().contains("${Passing::class.java.name}#role")
    }

    @Test
    fun `a loss should be found wherever the JSON holds its class`() {
        val lost = Lossy("a", Role.UNKNOWN)
        val whole = Lossy("a")
        val holders = listOf<(Lossy) -> Any>(
            { Nested(it) },
            { Listed(listOf(whole, it)) },
            { Mapped(mapOf("a" to whole, "b" to it)) },
            { Arrayed(arrayOf(it)) },
            { Paired("a" to it) },
            { Generic(Boxed(it)) },
            { InValueClass(Lines(listOf(it))) },
            { InBoxedValueClass(listOf(Lines(listOf(it)))) },
            { InJsonValue(AsValue(it)) },
            { Paid(Card(it)) },
        )
        holders.forEach { of ->
            val holder = of(lost)
            runCatching { inclusions.requireHeld(holder) }.exceptionOrNull().assert()
                .describedAs(holder.javaClass.simpleName).isInstanceOf(Misuse.State::class.java)
            inclusions.requireHeld(of(whole))
        }
        inclusions.requireHeld(Paid(Cash(1)))
    }

    @Test
    fun `a decimal left out should be told by its value, not its scale`() {
        inclusions.requireHeld(Priced(BigDecimal("0.00")))
        inclusions.requireHeld(Priced(BigDecimal("2.50")))
    }

    @Test
    fun `an entry a content filter leaves out should be refused`() {
        inclusions.requireHeld(Notes(mapOf("a" to "some")))
        refusal(Notes(mapOf("a" to "some", "b" to "none"))).assert()
            .contains("${Notes::class.java.name}#byName", NoneText::class.java.name)
        inclusions.requireHeld(NullNotes(mapOf("a" to "some")))
        refusal(NullNotes(mapOf("a" to null))).assert().contains("${NullNotes::class.java.name}#byName")
    }

    @Test
    fun `a computed property, an unset one and an object that refers back to itself should end the look`() {
        inclusions.requireHeld(Computed("a"))
        inclusions.requireHeld(Late())
        inclusions.requireHeld(Endless().apply { next = this })
    }

    @Test
    fun `a class should be taken to hold no filter only where that is proven`() {
        listOf(
            Plain::class.java,
            Cash::class.java,
            String::class.java,
            Role::class.java,
            InFreeShapes::class.java,
        ).forEach { type ->
            inclusions.mayHoldFilter(type).assert().describedAs(type.name).isFalse()
        }
        listOf(
            Kept::class.java,
            Generic::class.java,
            Paid::class.java,
            Listed::class.java,
            Arrayed::class.java,
            Paired::class.java,
            InOptional::class.java,
            InAtomic::class.java,
            InValueClass::class.java,
            InJsonValue::class.java,
            PropertyListed::class.java,
            NullUnfilteredValue::class.java,
            // Nothing is lost of a computed property, but one is read back where it is merged.
            Computed::class.java,
            // What the types do not tell: an open type, a serializer of its own, names of its own.
            Unlisted::class.java,
            OwnSerializer::class.java,
            BrokenSerializer::class.java,
            OpenAnyEntries::class.java,
            OpenAndAppended::class.java,
            ClassLevelFiltered::class.java,
            TwoJsonValues::class.java,
            ClassConverted::class.java,
            InlineWithJsonValue::class.java,
            DomainList::class.java,
            OnlyAppended::class.java,
            OnlyConverted::class.java,
            OnlyContentSer::class.java,
            OnlyContentConv::class.java,
        ).forEach { type ->
            inclusions.mayHoldFilter(type).assert().describedAs(type.name).isTrue()
        }
        inclusions.mayHoldFilter(InConcreteSealed::class.java).assert().isFalse()
        refusal(ClassLevelFiltered(Role.UNKNOWN)).assert()
            .contains(ClassLevelFiltered::class.java.name, UnknownRole::class.java.name)
        refusal(WithNonNull(null, Role.UNKNOWN)).assert().contains("${WithNonNull::class.java.name}#role")
        refusal(BothNoFilter(mapOf("a" to null))).assert().contains("${BothNoFilter::class.java.name}#notes")
        inclusions.requireHeld(BrokenSerializer("a"))
    }

    @Test
    fun `references, property-listed subtypes, throwing getters, and SameValues edge cases should behave cleanly`() {
        val lost = Lossy("a", Role.UNKNOWN)
        val whole = Lossy("a")
        refusal(InOptional(Optional.of(lost))).assert().contains("${Lossy::class.java.name}#role")
        inclusions.requireHeld(InOptional(Optional.of(whole)))
        inclusions.requireHeld(InOptional(Optional.empty()))
        refusal(InAtomic(AtomicReference(lost))).assert().contains("${Lossy::class.java.name}#role")
        inclusions.requireHeld(InAtomic(AtomicReference(whole)))
        inclusions.requireHeld(InAtomic(AtomicReference(null)))
        refusal(PropertyListed(LossyOpenItem(lost))).assert().contains("${Lossy::class.java.name}#role")
        inclusions.requireHeld(PropertyListed(LossyOpenItem(whole)))
        inclusions.requireHeld(ThrowingGetter())
        inclusions.requireHeld(UnreadableRoot(UnreadableSub(Role.UNKNOWN)))
        inclusions.requireHeld(NullableNotes(null))
        inclusions.requireHeld(OpenAndAppended(whole))
        refusal(OpenAndAppended(lost)).assert().contains("${Lossy::class.java.name}#role")
        @Suppress("UNCHECKED_CAST")
        val mismatched = WithBaseBox(IntBox(lost) as BaseBox<String>)
        refusal(mismatched).assert().contains("${Lossy::class.java.name}#role")
        FieldOnly("v", whole).touch().assert().isEqualTo("v")
        refusal(FieldOnly("v", lost)).assert().contains("${Lossy::class.java.name}#role")
        inclusions.requireHeld(ReadableParent.create(emptyMap()))
        refusal(
            ReadableParent::class.java.getDeclaredConstructor(ChildOnlyUnreadable::class.java)
                .apply { isAccessible = true }.newInstance(ChildOnlyUnreadable.of(Role.UNKNOWN)),
        ).assert().contains("${ChildOnlyUnreadable::class.java.name}#role")
        inclusions.requireHeld(
            PreservingParent::class.java.getDeclaredConstructor(ChildOnlyUnreadable::class.java)
                .apply { isAccessible = true }.newInstance(ChildOnlyUnreadable.of(Role.UNKNOWN)),
        )
        refusal(UnreadableParent(ChildOnlyUnreadable.of(Role.UNKNOWN))).assert()
            .contains("${ChildOnlyUnreadable::class.java.name}#role")
        refusal(ChildOnlyUnreadable.of(Role.UNKNOWN)).assert()
            .contains("${ChildOnlyUnreadable::class.java.name}#role")
    }

    @Test
    fun `polymorphic containers, generic envelopes, open entries, and reordered defaults should be checked`() {
        val lost = Lossy("a", Role.UNKNOWN)
        val whole = Lossy("a")
        refusal(InGenericEnvelope(Wrap(lost))).assert().contains("${Lossy::class.java.name}#role")
        inclusions.requireHeld(InGenericEnvelope(Wrap(whole)))

        val okListed = ListedNamed(NamedNone("some"))
        refusal(ListedContainer(listOf(ListedNamed(NamedNone("none"))))).assert()
            .contains("${NamedNone::class.java.name}#label", NoneText::class.java.name)
        refusal(ListedContainer(emptyList(), mapOf("k" to ListedNamed(NamedNone("none"))))).assert()
            .contains("${NamedNone::class.java.name}#label", NoneText::class.java.name)
        inclusions.requireHeld(ListedContainer(listOf(okListed), mapOf("k" to okListed)))

        val openLost = OpenAnyEntries().apply { put("a", NamedNone("none")) }
        val openOk = OpenAnyEntries().apply { put("a", NamedNone("some")) }
        refusal(openLost).assert().contains("${NamedNone::class.java.name}#label", NoneText::class.java.name)
        inclusions.requireHeld(openOk)
        inclusions.requireHeld(ThrowingAnyEntries())

        inclusions.requireHeld(DefaultMapHolder(linkedMapOf("b" to 2, "a" to 1)))
        inclusions.requireHeld(DefaultSetHolder(linkedSetOf(Role.SELLER, Role.BUYER)))

        SameValues().areSame(null, "a").assert().isFalse()
        SameValues().areSame("a", null).assert().isFalse()
        SameValues().areSame(BigDecimal("5.00"), 5).assert().isTrue()
        SameValues().areSame(BigDecimal("5.00"), BigDecimal("6.00")).assert().isFalse()
        SameValues().areSame(BigDecimal("5.00"), "5").assert().isFalse()
        SameValues().areSame("a", 1).assert().isFalse()
        SameValues().areSame(listOf("a"), listOf("a", "b")).assert().isFalse()
        SameValues().areSame(linkedMapOf("a" to 1, "b" to 2), linkedMapOf("b" to 2, "a" to 1)).assert().isTrue()
        SameValues().areSame(linkedMapOf("a" to 1), linkedMapOf("a" to 1, "b" to 2)).assert().isFalse()
        SameValues().areSame(linkedMapOf("a" to 1), linkedMapOf("a" to 2)).assert().isFalse()
        SameValues().areSame(linkedMapOf("a" to 1), linkedMapOf("b" to 1)).assert().isFalse()
        SameValues().areSame(linkedSetOf("a", "b"), linkedSetOf("b", "a")).assert().isTrue()
        SameValues().areSame(linkedSetOf("a"), linkedSetOf("a", "b")).assert().isFalse()
        SameValues().areSame(linkedSetOf("a"), linkedSetOf("b")).assert().isFalse()
        SameValues().areSame(Optional.of("a"), Optional.of("a")).assert().isTrue()
        SameValues().areSame(arrayOf("a"), arrayOf("a")).assert().isTrue()
        SameValues().areSame(arrayOf("a"), arrayOf("b")).assert().isFalse()
        val n1 = CyclicNode("x").apply { next = this }
        val n2 = CyclicNode("x").apply { next = this }
        n1.derived.assert().isEqualTo("x")
        SameValues().areSame(n1, n2).assert().isTrue()
    }
}
