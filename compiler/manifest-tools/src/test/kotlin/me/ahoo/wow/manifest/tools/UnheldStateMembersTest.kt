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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonBackReference
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIgnoreType
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonManagedReference
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.Nulls
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers.Why
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder
import java.time.OffsetDateTime
import java.util.ArrayDeque
import java.util.Collections
import java.util.Date
import java.util.EnumSet
import java.util.LinkedList
import java.util.Optional
import java.util.Queue
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.properties.Delegates
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

typealias HiddenLines = MutableSet<String>

/**
 * A state's member a sourcing function can assign is held by its snapshot only when Wow's JSON writes it and reads it
 * back (#9181): one Jackson ignores, does not see, or writes and does not read fails the generation, since a state
 * loaded from a snapshot would hold its construction value. Each row holds the build's answer to the snapshot's own
 * round trip, on a state whose member was assigned after construction, as its events would: a refused state's value
 * does not come back, an accepted state's does.
 */
class UnheldStateMembersTest {
    /** The issue's state: a counter its events set, which Wow's JSON ignores. */
    class Vault {
        var opened: Boolean = false

        @JsonIgnore
        var attempts: Int = 0
    }

    class GetterIgnored(val id: String = "i") {
        @get:JsonIgnore
        var seen: Int = 0
    }

    /** An ignored setter: Jackson ignores the whole property, its getter included. */
    class SetterIgnored(val id: String = "i") {
        @set:JsonIgnore
        var seen: Int = 0
    }

    class FieldIgnored(val id: String = "i") {
        @field:JsonIgnore
        var seen: Int = 0
    }

    @JsonIgnoreProperties("seen")
    class ClassIgnored(val id: String = "i") {
        var seen: Int = 0
    }

    @JsonIgnoreProperties("seen")
    open class IgnoringBase(val id: String = "i")

    class SupertypeIgnored : IgnoringBase() {
        var seen: Int = 0
    }

    @JsonIgnoreType
    class Hidden(val value: String = "h")

    class IgnoredTypeVar(val id: String = "i") {
        var hidden: Hidden = Hidden()
    }

    class IgnoredLateinit(val id: String = "i") {
        @JsonIgnore
        lateinit var seen: String

        fun seenOrNull(): String? = if (this::seen.isInitialized) seen else null
    }

    class IgnoredDelegated(val id: String = "i") {
        @get:JsonIgnore
        var seen: Int by Delegates.observable(0) { _, _, _ -> }
    }

    class JvmFieldTransient(val id: String = "i") {
        @JvmField
        @Transient
        var seen: Int = 0
    }

    class PrivateVar(val id: String = "i") {
        private var seen: Int = 0

        fun bump(by: Int) {
            seen += by
        }

        fun seenOf(): Int = seen
    }

    class ReadOnlyVar(val id: String = "i") {
        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        var seen: Int = 0
    }

    @JsonIgnoreProperties(value = ["seen"], allowGetters = true)
    class GettersAllowed(val id: String = "i") {
        var seen: Int = 0
    }

    class Box(val label: String = "b") {
        @JsonIgnore
        var seen: Int = 0
    }

    class HoldsBox(val box: Box = Box())

    class Inner(val label: String = "b") {
        @JsonIgnore
        var seen: Int = 0
    }

    class UnwrapsInner(@field:JsonUnwrapped val inner: Inner = Inner())

    class Item(val label: String = "b") {
        @JsonIgnore
        var seen: Int = 0
    }

    class ListsItems(val items: List<Item> = listOf(Item()))

    class PrivateSet(val id: String = "i") {
        var seen: Int = 0
            private set

        fun bump(by: Int) {
            seen += by
        }
    }

    class InternalSet(val id: String = "i") {
        var seen: Int = 0
            internal set
    }

    class CreatorVar(var seen: Int = 0)

    class Plain(var seen: Int = 0)

    /** An unwrapped var: its reader reads it from its owner's names, by a handler of its own. */
    class UnwrappedVar(val id: String = "i") {
        @field:JsonUnwrapped
        var plain: Plain = Plain()
    }

    class WrittenLateinit(val id: String = "i") {
        lateinit var seen: String
    }

    class Derived(val seen: Int = 0) {
        val initialized: Int = 7
        val doubled: Int by lazy { seen * 2 }
        val shout: String get() = "x$seen"

        companion object {
            const val LIMIT: Int = 3

            @JvmStatic
            var created: Int = 0

            @JvmField
            var built: Int = 0
        }
    }

    /** An internal var, whose accessors Kotlin names `region$module`: its own field, so no other member escapes. */
    class InternalBeside(val id: String = "i") {
        internal var region: String = ""

        @JsonIgnore
        var seen: Int = 0
    }

    class InternalAlone(val id: String = "i") {
        internal var region: String = ""
    }

    /** A var whose accessors `@JvmName` renames: its own field, so no other member escapes. */
    class JvmNamedBeside(val id: String = "i") {
        @get:JvmName("getPinCode")
        @set:JvmName("setPinCode")
        var pin: String = ""

        @JsonIgnore
        var seen: Int = 0
    }

    /** A transient var Jackson writes and reads through its accessors: its own field, so no other member escapes. */
    class TransientBeside(val id: String = "i") {
        @Transient
        var note: String = ""

        @JsonIgnore
        var seen: Int = 0
    }

    class TransientVar(val id: String = "i") {
        @Transient
        var seen: Int = 0
    }

    class WrittenDelegated(val id: String = "i") {
        var seen: Int by Delegates.observable(0) { _, _, _ -> }
    }

    /**
     * A private backing member behind a computed property Wow's JSON writes and reads back: its setter may set any
     * member of its class, and the build cannot tell which, so none of the class's own is refused.
     */
    class BackingProperty(val id: String = "i") {
        private var backing: Int = 0

        var seen: Int
            get() = backing
            set(value) {
                backing = value
            }
    }

    /** An any-getter's map, written as entries under their own names, which no any-setter reads back. */
    class AnyGetterOnly(val id: String = "i") {
        @get:JsonAnyGetter
        var extras: Map<String, Any?> = emptyMap()
    }

    /** An any-getter and an any-setter of a private map: the entries come back, through members the build cannot tell. */
    class AnyEntries(val id: String = "i") {
        private var entries: MutableMap<String, Any?> = linkedMapOf()

        @JsonAnyGetter
        fun any(): Map<String, Any?> = entries

        @JsonAnySetter
        fun set(key: String, value: Any?) {
            entries[key] = value
        }
    }

    /**
     * A private var a constructor parameter fills, written through a computed getter: the creator may set any member of
     * the class, so none is refused.
     */
    class Account(balance: Long = 0) {
        private var current: Long = balance
        val balance: Long get() = current

        fun deposit(amount: Long) {
            current += amount
        }
    }

    /**
     * The known miss of that exemption: the class's ignored var is taken too, though its snapshot loses it, since the
     * build cannot tell which member the creator sets.
     */
    class Cart(items: List<String> = emptyList()) {
        private val lines: List<String> = items
        val items: List<String> get() = lines

        @JsonIgnore
        var checkouts: Int = 0
    }

    /** A builder's state: the builder reads each value back, the built class's vars among them. */
    @JsonDeserialize(builder = BuiltVar.Builder::class)
    class BuiltVar(val id: String) {
        var seen: Int = 0

        @JsonPOJOBuilder(withPrefix = "with")
        class Builder {
            private var id: String = ""
            private var seen: Int = 0

            fun withId(value: String): Builder = apply { id = value }

            fun withSeen(value: Int): Builder = apply { seen = value }

            fun build(): BuiltVar = BuiltVar(id).also { it.seen = seen }
        }
    }

    /** A polymorphic value whose branch holds an ignored var. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(Circle::class, name = "circle"))
    sealed interface Figure

    class Circle(val radius: Int = 1) : Figure {
        @JsonIgnore
        var seen: Int = 0
    }

    class HoldsFigure(val figure: Figure = Circle())

    /** A value its own deserializer reads whole, dropping its ignored var (#10389). */
    @JsonDeserialize(using = WholeTagReader::class)
    class WholeTag(val label: String = "t") {
        @JsonIgnore
        var seen: Int = 0
    }

    class WholeTagReader : ValueDeserializer<WholeTag>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): WholeTag =
            WholeTag(p.readValueAsTree<JsonNode>().get("label").asString())
    }

    class HoldsWholeTag(val tag: WholeTag = WholeTag())

    /** A value its own deserializer reads whole while preserving its var. */
    @JsonDeserialize(using = KeptWholeTagReader::class)
    class KeptWholeTag(val label: String = "t") {
        var seen: Int = 0
    }

    class KeptWholeTagReader : ValueDeserializer<KeptWholeTag>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): KeptWholeTag {
            val tree = p.readValueAsTree<JsonNode>()
            return KeptWholeTag(tree.get("label").asString()).also { it.seen = tree.get("seen").asInt() }
        }
    }

    class HoldsKeptWholeTag(val tag: KeptWholeTag = KeptWholeTag())

    /** A custom-deserialized class the probe cannot construct: warns instead of refusing on a guess. */
    @JsonDeserialize(using = UnbuiltWholeTagReader::class)
    class UnbuiltWholeTag(val code: UpCode) {
        @JsonIgnore
        var seen: Int = 0
    }

    class UnbuiltWholeTagReader : ValueDeserializer<UnbuiltWholeTag>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UnbuiltWholeTag =
            UnbuiltWholeTag(UpCode(p.readValueAsTree<JsonNode>().get("code").asString()))
    }

    class HoldsUnbuiltWholeTag(val tag: UnbuiltWholeTag)

    data class Line(val sku: String = "")

    /**
     * Backing properties: a private member behind a getter-only val. Wow's JSON (Jackson 3) uses no getter as a setter
     * (`USE_GETTERS_AS_SETTERS` is off), so it writes the val and reads none of it back, a collection's no more than a
     * scalar's: the var is refused, the val of a mutable collection is not, since a snapshot of one that is filled does
     * not write back as it was and the kernel replays the log.
     */
    class BackedList(val id: String = "i") {
        private var backing: MutableList<Line> = mutableListOf()
        val items: List<Line> get() = backing

        fun add(item: Line) {
            backing.add(item)
        }
    }

    class BackedValList(val id: String = "i") {
        private val backing: MutableList<Line> = mutableListOf()
        val items: List<Line> get() = backing

        fun add(item: Line) {
            backing.add(item)
        }
    }

    class BackedCount(val id: String = "i") {
        private var backing: Int = 0
        val count: Int get() = backing

        fun bump() {
            backing += 1
        }
    }

    class BackedMap(val id: String = "i") {
        private var backing: MutableMap<String, Int> = linkedMapOf()
        val tags: Map<String, Int> get() = backing

        fun put(key: String, value: Int) {
            backing[key] = value
        }
    }

    /** The way out: the property's own setter, private, which Jackson takes. */
    class PrivateSetList(val id: String = "i") {
        var items: List<Line> = emptyList()
            private set

        fun add(item: Line) {
            items = items + item
        }
    }

    /** Vals of a mutable collection, map or array that takes an element Wow's JSON does not show (#10405). */
    class IgnoredMutableList(val id: String = "i") {
        @JsonIgnore
        val seen: MutableList<Int> = mutableListOf()
    }

    open class HiddenSet(val id: String = "i") {
        private val refunded = mutableSetOf<String>()

        fun refund(line: String) {
            refunded += line
        }

        fun refundedOf(): Set<String> = refunded.toSet()
    }

    class HiddenInBase : HiddenSet()

    class HoldsHiddenSet(val held: HiddenSet = HiddenSet())

    class HiddenMap(val id: String = "i") {
        private val counts = hashMapOf<Region, MutableList<Line>>()

        fun count(region: Region, line: Line) {
            counts.getOrPut(region) { mutableListOf() } += line
        }

        fun countsOf(): Map<Region, List<Line>> = counts.toMap()
    }

    enum class Region { EU, US }

    class HiddenArray(val id: String = "i") {
        private val slots = LongArray(2)

        fun fill(index: Int, value: Long) {
            slots[index] = value
        }

        fun slotsOf(): List<Long> = slots.toList()
    }

    open class HiddenQueue(val id: String = "i") {
        protected val waiting: Queue<Line> = LinkedList()

        fun wait(line: Line) {
            waiting += line
        }

        fun waitingOf(): List<Line> = waiting.toList()
    }

    /** An element's class the build has no sample of: its constructor checks its text. */
    data class LineId(val value: String) {
        init {
            require(value.startsWith("line-"))
        }
    }

    class HiddenIds(val id: String = "i") {
        private val refunded = mutableSetOf<LineId>()

        fun refund(line: LineId) {
            refunded += line
        }

        fun refundedOf(): Set<LineId> = refunded.toSet()
    }

    class ShownIds(val id: String = "i") {
        val ids: MutableSet<LineId> = mutableSetOf()
    }

    class HiddenIdMap(val id: String = "i") {
        private val refunded = mutableMapOf<String, LineId>()

        fun refund(line: LineId) {
            refunded[line.value] = line
        }

        fun refundedOf(): Map<String, LineId> = refunded.toMap()
    }

    /** Shown by a getter that takes an element of its class alone: the writer looks at what is added. */
    class ShownFirstId(val id: String = "i") {
        private val refunded = mutableSetOf<LineId>()
        val first: String? get() = refunded.firstOrNull()?.value
    }

    /** What the build can neither add to nor take from. */
    class Unchangeable(val id: String = "i") {
        private val fixed: MutableSet<String> = Collections.emptySet()
        private val index: MutableMap<String, String> = Collections.emptyMap()
        private val slots = arrayOfNulls<LineId>(2)

        fun sizeOf(): Int = fixed.size + index.size + slots.size
    }

    class HiddenInList(val held: List<HiddenSet> = listOf(HiddenSet()))

    class HiddenInMap(val held: Map<String, HiddenSet> = mapOf("a" to HiddenSet()))

    class HiddenInOptional(val held: Optional<HiddenSet> = Optional.of(HiddenSet()))

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
    @JsonSubTypes(JsonSubTypes.Type(HiddenKind.Filled::class, name = "filled"))
    sealed interface HiddenKind {
        class Filled(val id: String = "i") : HiddenKind {
            private val seen = mutableSetOf<String>()

            fun see(name: String) {
                seen += name
            }

            fun seenOf(): Set<String> = seen.toSet()
        }
    }

    class HiddenInUnion(val held: HiddenKind = HiddenKind.Filled())

    /** Held at every level of a type that holds itself. */
    class HiddenTree(val id: String = "i", val children: List<HiddenTree> = emptyList()) {
        private val seen = mutableSetOf<String>()

        fun see(name: String) {
            seen += name
        }

        fun seenOf(): Set<String> = seen.toSet()
    }

    class HiddenFullSet(val id: String = "i") {
        private val open: MutableSet<Region> = EnumSet.allOf(Region::class.java)

        fun close(region: Region) {
            open -= region
        }

        fun openOf(): Set<Region> = open.toSet()
    }

    class Counter {
        var count: Int = 0
    }

    class HiddenCounters(val id: String = "i") {
        private val counters = Array(2) { Counter() }

        fun count(index: Int) {
            counters[index].count += 1
        }

        fun countsOf(): List<Int> = counters.map { it.count }
    }

    class HiddenAlias(val id: String = "i") {
        private val refunded: HiddenLines = mutableSetOf()

        fun refund(line: String) {
            refunded += line
        }

        fun refundedOf(): Set<String> = refunded.toSet()
    }

    open class HiddenOfBound<C : MutableSet<String>>(private val refunded: C) {
        fun refund(line: String) {
            refunded += line
        }

        fun refundedOf(): Set<String> = refunded.toSet()
    }

    class HiddenBound(val id: String = "i") : HiddenOfBound<MutableSet<String>>(mutableSetOf())

    open class OverriddenSet {
        open val seen: MutableSet<String> = mutableSetOf()
    }

    class OverridingSet(val id: String = "i") : OverriddenSet() {
        override val seen: MutableSet<String> = mutableSetOf()
    }

    class HolderIncludesId(@field:JsonIncludeProperties("id") val held: ShownSet = ShownSet())

    class ShownSet(val id: String = "i") {
        val seen: MutableSet<String> = mutableSetOf()
    }

    class HolderIgnoresSet(@field:JsonIgnoreProperties("seen") val held: ShownSet = ShownSet())

    /** The ways out, and vals that are no such collection. */
    class ShownCollections(val id: String = "i") {
        val lines: MutableList<Line> = mutableListOf()
        var tags: MutableSet<String> = mutableSetOf()
            private set
    }

    class NotFilled(val id: String = "i") {
        private val names: Set<String> = linkedSetOf("a", "b")
        private val none = emptyArray<String>()
        private val never: MutableSet<String>? = null
        private val upper: MutableList<String> by lazy { mutableListOf(id.uppercase()) }

        /** Made anew by a computed property, so no snapshot has to hold it. */
        val view: HiddenSet get() = HiddenSet(id)

        fun allOf(): List<String> = names.toList() + none + never.orEmpty() + upper
    }

    /** One the constructor derives from what is written: what is added to it alone shows nowhere either. */
    class DerivedIndex(val lines: MutableList<Line> = mutableListOf()) {
        private val bySku = lines.associateBy { it.sku }.toMutableMap()

        fun lineOf(sku: String): Line? = bySku[sku]
    }

    /** Collections the build cannot tell a sourcing function fills: in another object, or of a type Kotlin infers. */
    class HeldInReference(val id: String = "i") {
        private val refunded = AtomicReference(mutableSetOf<String>())

        fun refund(line: String) {
            refunded.get() += line
        }

        fun refundedOf(): Set<String> = refunded.get().toSet()
    }

    class TypedByJava(val id: String = "i") {
        private val refunded = Collections.synchronizedSet(mutableSetOf<String>())

        fun refund(line: String) {
            refunded += line
        }

        fun refundedOf(): Set<String> = refunded.toSet()
    }

    /** One the build makes no instance of. */
    class UnbuiltHiddenSet(val id: String) {
        init {
            require(id.startsWith("order-"))
        }

        private val refunded = mutableSetOf<String>()

        /** Written under its name, so it is told of no more than any other. */
        val lines: MutableList<Line> = mutableListOf()

        fun refundedOf(): Set<String> = refunded.toSet()
    }

    private fun fragment(state: Class<*>) = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(AggregateManifest("plan", state = StateManifest(schemaRef(state.name)))),
            ),
        ),
    )

    private fun complete(state: Class<*>, overrides: Map<String, String> = emptyMap()): Result<Manifest> = runCatching {
        SchemaIntrospector(javaClass.classLoader, overrides, WrittenModels()).complete(fragment(state))
    }

    private fun roundTrip(value: Any): Any =
        StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(value), value.javaClass)

    @ParameterizedTest(name = "{0}")
    @MethodSource("refused")
    fun `a state member a snapshot does not hold should fail the generation`(
        name: String,
        state: Any,
        valueOf: (Any) -> Any?,
        site: String,
    ) {
        val refusal = complete(state.javaClass).exceptionOrNull()
        refusal.assert().describedAs(name).isInstanceOf(IllegalStateException::class.java)
        refusal!!.message.assert().contains(
            "States whose classes hold a value a sourcing function can assign that Wow's JSON does not write and " +
                "read back: shop.plan state (${state.javaClass.name}): $site",
            "a state loaded from one holds the value such a member's class gives on construction",
            "or make it a val, a by lazy val or a computed getter derived from the members Wow's JSON writes",
        )
        val back = runCatching { roundTrip(state) }
        (back.isFailure || valueOf(back.getOrThrow()) != valueOf(state)).assert()
            .describedAs("$name: its snapshot does not hold the value")
            .isTrue()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("filled")
    fun `a val whose collection fills unseen should fail the generation, with its own ways out (#10405)`(
        name: String,
        state: Any,
        valueOf: (Any) -> Any?,
        site: String,
    ) {
        complete(state.javaClass).exceptionOrNull()?.message.assert().describedAs(name).isNotNull()
            .contains("States with a val whose collection a sourcing function can fill unseen: shop.plan state", site)
            .contains("Make it a public val that is not ignored, or a var with a private setter")
            .doesNotContain("by lazy")
        valueOf(roundTrip(state)).assert().describedAs("$name: its snapshot does not hold it")
            .isNotEqualTo(valueOf(state))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("accepted")
    fun `a state whose assigned members its snapshot holds should build`(
        name: String,
        state: Any,
        valueOf: (Any) -> Any?,
    ) {
        complete(state.javaClass).exceptionOrNull().assert().describedAs(name).isNull()
        valueOf(roundTrip(state)).assert().describedAs("$name: its snapshot reads back").isEqualTo(valueOf(state))
    }

    @Test
    fun `a private val list behind a getter-only val should build, since its snapshot does not write back as it was`() {
        complete(BackedValList::class.java).exceptionOrNull().assert().isNull()
        val state = BackedValList().also { it.add(Line("a")) }
        val snapshot = StateJson.mapper.writeValueAsString(state)
        snapshot.assert().contains("\"items\":[{\"sku\":\"a\"}]")
        // What the kernel compares before it takes a snapshot, and replays the log on.
        StateJson.mapper.writeValueAsString(roundTrip(state)).assert().isNotEqualTo(snapshot)
    }

    @Test
    fun `a mutable index a constructor derives should be refused, since what is added to it alone shows nowhere`() {
        complete(DerivedIndex::class.java).exceptionOrNull()?.message.assert().isNotNull()
            .contains("${DerivedIndex::class.java.name}#bySku")
    }

    @Test
    fun `a collection the build cannot tell is filled should build, though a snapshot loses what is added`() {
        val states = mapOf<Any, (Any) -> Set<String>>(
            JavaHiddenSet().also { it.refund("a") } to { (it as JavaHiddenSet).refundedOf() },
            HeldInReference().also { it.refund("a") } to { (it as HeldInReference).refundedOf() },
            TypedByJava().also { it.refund("a") } to { (it as TypedByJava).refundedOf() },
        )
        states.forEach { (state, refundedOf) ->
            val name = state.javaClass.simpleName
            complete(state.javaClass).exceptionOrNull().assert().describedAs(name).isNull()
            refundedOf(state).assert().describedAs(name).containsExactly("a")
            refundedOf(roundTrip(state)).assert().describedAs(name).isEmpty()
        }
    }

    @Test
    fun `a collection a getter reads an element of should build, whatever the build puts into it`() {
        complete(ShownFirstId::class.java).exceptionOrNull().assert().isNull()
    }

    @Test
    fun `a val the build can neither add to nor take from should build with a warning that names it`() {
        val warnings = mutableListOf<String>()
        val type = Unchangeable::class.java
        UnheldStateMembers.problems("shop.plan state", type, WrittenModels(), warnings::add).assert().isEmpty()
        warnings.map { it.substringAfter("${type.name}#").substringBefore(" ") }.assert()
            .containsExactlyInAnyOrder("fixed", "index", "slots")
        warnings.forEach { it.assert().startsWith("The build could neither add an element to ") }
    }

    @Test
    fun `a val of a class the build makes no instance of should build with a warning`() {
        val warnings = mutableListOf<String>()
        val type = UnbuiltHiddenSet::class.java
        UnheldStateMembers.problems("shop.plan state", type, WrittenModels(), warnings::add).assert().isEmpty()
        warnings.assert().hasSize(1)
        warnings.single().assert().contains("The build could not probe ${type.name}")
    }

    /** A back reference, which its reader sets from its holder: a forward one, a managed reference, is written and read. */
    class Child(val name: String = "c") {
        @JsonBackReference
        var parent: Parent? = null
    }

    class Parent(val note: String = "n") {
        @JsonManagedReference
        var child: Child? = null
    }

    @Test
    fun `a back reference its reader sets from its holder should build, its snapshot giving the holder back`() {
        // A managed reference builds only under a declared schema; the back reference is still walked.
        complete(Parent::class.java, mapOf(Parent::class.java.name to """{"type":"object"}"""))
            .exceptionOrNull().assert().isNull()
        val parent = Parent().also { parent -> parent.child = Child().also { it.parent = parent } }
        val back = roundTrip(parent) as Parent
        (back.child?.parent === back).assert().isTrue()
    }

    @Test
    fun `a class whose creator reads a property of no field of its own still refuses an ignored var lost in round trip`() {
        val refusal = complete(Cart::class.java).exceptionOrNull()
        refusal.assert().isInstanceOf(IllegalStateException::class.java)
        refusal!!.message.assert().contains("${Cart::class.java.name}#checkouts (${Why.IGNORED.text})")
        val state = Cart(listOf("x")).also { it.checkouts = 3 }
        (roundTrip(state) as Cart).checkouts.assert().isEqualTo(0)
    }

    /** Non-`data` value class (identity `equals`): used to verify round-trip equality compares JSON content (#9213). */
    class PlainLine(val sku: String = "")

    /** Valid creator-backed private `var` holding non-`data` objects: snapshot restores them, must not false-refuse. */
    class CreatorPlainLines(val id: String = "i", items: List<PlainLine> = emptyList()) {
        private var backing: MutableList<PlainLine> = items.toMutableList()
        val items: List<PlainLine> get() = backing

        fun add(line: PlainLine) {
            backing.add(line)
        }
    }

    /** Broken getter-only private `var` holding non-`data` objects with no creator: snapshot drops them, must refuse. */
    class BrokenPlainLines(val id: String = "i") {
        private var backing: MutableList<PlainLine> = mutableListOf()
        val items: List<PlainLine> get() = backing

        fun add(line: PlainLine) {
            backing.add(line)
        }
    }

    @Test
    fun `EXTERNAL_PROPERTY type id does not cause false refusal in UnheldStateMembers`() {
        UnheldStateMembers.problems("s", MxExternalTypeId::class.java, WrittenModels()).assert().isEmpty()
    }

    @Test
    fun `creator-backed private var holding non-data objects passes while getter-only private var is refused`() {
        complete(CreatorPlainLines::class.java).exceptionOrNull().assert().isNull()
        val held = CreatorPlainLines("i").also { it.add(PlainLine("a")) }
        (roundTrip(held) as CreatorPlainLines).items.map { it.sku }.assert().containsExactly("a")

        val refusal = complete(BrokenPlainLines::class.java).exceptionOrNull()
        refusal.assert().isInstanceOf(IllegalStateException::class.java)
        refusal!!.message.assert().contains("${BrokenPlainLines::class.java.name}#backing (${Why.UNSEEN.text})")
        val lost = BrokenPlainLines("i").also { it.add(PlainLine("a")) }
        (roundTrip(lost) as BrokenPlainLines).items.assert().isEmpty()
    }

    @Test
    fun `a state whose class the run does not hold should be passed over`() {
        val fragment = fragment(Vault::class.java)
        UnheldStateMembers.problems(fragment, emptyMap(), WrittenModels()).assert().isEmpty()
        val key = Manifest.schemaKey(fragment.contexts.single().aggregates.single().state.schema)
        UnheldStateMembers.problems(fragment, mapOf(key to Vault::class.java), WrittenModels()).map { it.name }
            .assert().containsExactly("attempts")
    }

    @Test
    fun `a value its own deserializer reads whole is probed — refused when it loses a var, accepted when kept, warned when unbuildable`() {
        val state = HoldsWholeTag().also { it.tag.seen = 3 }
        (roundTrip(state) as HoldsWholeTag).tag.seen.assert().isEqualTo(0)
        val refusal = complete(HoldsWholeTag::class.java).exceptionOrNull()
        refusal.assert().isInstanceOf(IllegalStateException::class.java)
        refusal!!.message.assert().contains("${WholeTag::class.java.name}#seen (${Why.IGNORED.text})")

        val kept = HoldsKeptWholeTag().also { it.tag.seen = 3 }
        (roundTrip(kept) as HoldsKeptWholeTag).tag.seen.assert().isEqualTo(3)
        complete(HoldsKeptWholeTag::class.java).exceptionOrNull().assert().isNull()

        val warnings = mutableListOf<String>()
        UnheldStateMembers.problems("s", HoldsUnbuiltWholeTag::class.java, WrittenModels(), warnings::add)
            .assert().isEmpty()
        warnings.assert().hasSize(1)
        warnings.single().assert().contains(UnbuiltWholeTag::class.java.name, "code")

        val holderIgnored = complete(HoldsHolderIgnoredKeptTag::class.java).exceptionOrNull()
        holderIgnored.assert().isInstanceOf(IllegalStateException::class.java)
        holderIgnored!!.message.assert().contains("${KeptWholeTag::class.java.name}#seen (${Why.IGNORED.text})")
    }

    class HoldsHolderIgnoredKeptTag(val id: String = "i") {
        @JsonIgnoreProperties("seen")
        val tag: KeptWholeTag = KeptWholeTag()
    }

    @Test
    fun `every member of a state a snapshot does not hold should be named in one message`() {
        val refusal = complete(TwoUnheld::class.java).exceptionOrNull()
        refusal?.message.assert().contains(
            "${TwoUnheld::class.java.name}#first (${Why.IGNORED.text}), " +
                "${TwoUnheld::class.java.name}#second (${Why.TRANSIENT.text})",
        )
    }

    class TwoUnheld(val id: String = "i") {
        @JsonIgnore
        var first: Int = 0

        @JvmField
        @Transient
        var second: Int = 0

        fun secondOf(): Int = second
    }

    // --- #9290 fixtures ---

    class RequiredCtorNonEmpty(
        val id: String,
        @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
        var note: String,
    )

    class RequiredCtorNonDefault(
        val id: String,
        @get:JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var retries: Int,
    )

    class LateinitNonEmpty(val id: String = "i") {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        lateinit var note: String
    }

    @JsonIgnoreProperties(value = ["note"], allowGetters = true)
    class AllowGettersLateinit(val id: String = "i") {
        lateinit var note: String
    }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    class ClassLevelNonEmptyHarmlessTags(
        val id: String,
        var tags: List<String> = emptyList(),
    )

    class GuardedInitBesideNonEmpty(val id: String = "i", status: String = "OPEN") {
        init {
            require(status.isNotEmpty())
        }

        private var _status: String = status
        val status: String get() = _status

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var tags: List<String> = emptyList()
    }

    class GuardedSetterBesideNonEmpty(val id: String = "i") {
        private var _status: String = "OPEN"
        var status: String
            get() = _status
            set(value) {
                require(value.isNotEmpty())
                _status = value
            }

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var tags: List<String> = emptyList()
    }

    class GuardedInitMapBesideNonEmpty(
        val id: String = "i",
        lines: Map<String, String> = mapOf("a" to "b"),
    ) {
        init {
            require(lines.isNotEmpty())
        }

        private var _lines: Map<String, String> = lines
        val lines: Map<String, String> get() = _lines

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var tags: List<String> = emptyList()
    }

    class GuardedSetterMapBesideNonEmpty(val id: String = "i") {
        private var _lines: Map<String, String> = mapOf("a" to "b")
        var lines: Map<String, String>
            get() = _lines
            set(value) {
                require(value.isNotEmpty())
                _lines = value
            }

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var tags: List<String> = emptyList()
    }

    class NullableParamNonEmpty(val id: String, note: String?) {
        @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
        var note: String = requireNotNull(note)
    }

    // --- #9291 fixtures ---

    class CreatorBackedNonNull(val id: String = "i", banner: String? = "WELCOME") {
        private var _banner: String? = banner

        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val banner: String? get() = _banner

        fun clear() {
            _banner = null
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    class ClassLevelNonNullCreatorBacked(val id: String = "i", banner: String? = "WELCOME") {
        private var _banner: String? = banner
        val banner: String? get() = _banner

        fun clear() {
            _banner = null
        }
    }

    class SetterBackedNonNull(val id: String = "i") {
        private var _banner: String? = "WELCOME"

        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String?
            get() = _banner
            set(value) {
                _banner = value
            }
    }

    class SetterBackedSkipNull(val id: String = "i") {
        private var _banner: String? = "WELCOME"

        @set:JsonSetter(nulls = Nulls.SKIP)
        var banner: String?
            get() = _banner
            set(value) {
                _banner = value
            }
    }

    class MultiPropertyBridgedNonEmpty(val id: String = "i", tags: List<String> = listOf("init")) {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        var harmlessFirst: String? = null

        private var _tags: MutableList<String> = tags.toMutableList()

        @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
        val tags: List<String> get() = _tags
    }

    class MultiPropertyBridgedNulls(val id: String = "i") {
        @JsonSetter(nulls = Nulls.SKIP)
        var harmlessFirst: String? = null

        private var _banner: String? = null

        @set:JsonSetter(nulls = Nulls.AS_EMPTY)
        var banner: String?
            get() = _banner
            set(value) {
                _banner = value
            }
    }

    class HarmlessBridgedBesideNonEmpty(val id: String = "i", label: String = "init") {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var emptyTag: String = ""

        private var _label: String = label
        val label: String get() = _label
    }

    // --- #9292 fixtures ---

    class NonEmptyConcreteCollections {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var list: ArrayList<String> = arrayListOf("default")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var set: HashSet<String> = hashSetOf("default")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var map: LinkedHashMap<String, String> = linkedMapOf("k" to "v")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var queue: ArrayDeque<String> = ArrayDeque(listOf("default"))
    }

    class NonEmptyNullableArrayList {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var tags: ArrayList<String>? = null
    }

    class HarmlessNonEmptyArrayDeque {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var queue: ArrayDeque<String> = ArrayDeque()
    }

    class UnseenConcreteCollections {
        var id: String = "i"
        private var tags: TreeSet<String> = TreeSet()
        private var queue: LinkedList<String> = LinkedList()
        private var attrs: ConcurrentHashMap<String, Int> = ConcurrentHashMap()

        fun addEntries() {
            tags.add("a")
            queue.add("b")
            attrs["k"] = 1
        }
    }

    // --- #9227 fixtures ---

    open class ShadowedPrivateBase {
        private var data: Int = 0

        fun bump(by: Int) {
            data += by
        }

        fun dataOf(): Int = data
    }

    class ShadowedByIgnoredVal(val id: String = "i") : ShadowedPrivateBase() {
        @JsonIgnore
        val data: Int = 0
    }

    class ShadowedByIgnoredVar(val id: String = "i") : ShadowedPrivateBase() {
        @JsonIgnore
        var data: Int = 0
    }

    class StaticShadowedByIgnoredVal : ShadowedPrivateBase {
        val id: String

        @JsonIgnore
        val data: Int = 0

        constructor(@JsonProperty("id") id: String) {
            this.id = id
        }
    }

    class ConflictingAccessState(val id: String = "i") {
        @field:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var secret: Int = 0
    }

    class StaticConflictingAccessState {
        val id: String

        @field:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var secret: Int = 0

        constructor(@JsonProperty("id") id: String) {
            this.id = id
        }
    }

    // --- #9319 fixtures ---

    @JsonIgnoreType
    data class SecretTag(val value: String = "s")

    @JsonIgnoreType
    class UninstantiableSecretTag {
        val value: String

        constructor(@JsonProperty("value") value: String) {
            this.value = value
        }
    }

    class GenericBox<T>(val label: String = "b") {
        var payload: T? = null
    }

    class StateWithGenericIgnored(val id: String = "i") {
        var box: GenericBox<SecretTag> = GenericBox()
    }

    class StateWithUninstantiableGenericIgnored(val id: String = "i") {
        var box: GenericBox<UninstantiableSecretTag> = GenericBox()
    }

    class StateWithGenericHeld(val id: String = "i") {
        var box: GenericBox<String> = GenericBox()
    }

    class StateWithJavaGenericIgnored(val id: String = "i") {
        var box: JavaSnapshotProbeFixtures.JavaGenericBox<SecretTag> = JavaSnapshotProbeFixtures.JavaGenericBox()
    }

    open class BaseNonEmpty<T>(initial: T) {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var item: T = initial
    }

    class SubNonEmptyString : BaseNonEmpty<String>("WELCOME")

    @JvmInline
    value class RetryLimit(val value: Int)

    @JvmInline
    value class PositiveLimit(val value: Int) {
        init {
            require(value > 0) { "limit must be positive" }
        }
    }

    @JvmInline
    value class BannerText(val value: String)

    class ValueClassNonDefaultState {
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var retries: RetryLimit = RetryLimit(3)
    }

    class ValidatedValueClassNonDefaultState {
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var retries: PositiveLimit = PositiveLimit(3)
    }

    class ValueClassNonEmptyState {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var banner: BannerText = BannerText("WELCOME")
    }

    class KotlinDurationNonDefaultState {
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var timeout: Duration = 5.seconds
    }

    class DelegatedNonEmptyState {
        @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
        var banner: String by Delegates.observable("WELCOME") { _, _, _ -> }
    }

    class DelegatedNonDefaultState {
        @get:JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var retries: Int by Delegates.observable(3) { _, _, _ -> }
    }

    class ValidatedIdNonNullState(val id: String) {
        init {
            require(id.isNotBlank()) { "id must not be blank" }
        }

        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = "WELCOME"
    }

    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    class ClassNonDefaultRequiredCtor(val id: String) {
        var retries: Int = 3
    }

    class NonDefaultJavaDateState {
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var at: Date = Date(1000L)
    }

    class PrivateListFromRequiredCtor(val id: String, val initialTags: List<String>) {
        private var activeTags: MutableList<String> = initialTags.toMutableList()

        fun addTag(tag: String) {
            activeTags.add(tag)
        }

        fun activeTagsOf(): List<String> = activeTags.toList()
    }

    class PrivateSetFromRequiredCtor(val id: String, val initialTags: Set<String>) {
        private var activeTags: MutableSet<String> = initialTags.toMutableSet()

        fun addTag(tag: String) {
            activeTags.add(tag)
        }

        fun activeTagsOf(): Set<String> = activeTags.toSet()
    }

    class PrivateMapFromRequiredCtor(val id: String, val initialMeta: Map<String, String>) {
        private var activeMeta: MutableMap<String, String> = initialMeta.toMutableMap()

        fun putMeta(k: String, v: String) {
            activeMeta[k] = v
        }

        fun activeMetaOf(): Map<String, String> = activeMeta.toMap()
    }

    data class Money(val amount: Long, val currency: String)

    class PrivateDataFromRequiredCtor(val id: String, val initialBalance: Money) {
        private var currentBalance: Money = initialBalance

        fun credit(delta: Long) {
            currentBalance = currentBalance.copy(amount = currentBalance.amount + delta)
        }

        fun balanceOf(): Money = currentBalance
    }

    class PrivateOffsetDateTimeFromRequiredCtor(val id: String, val createdAt: OffsetDateTime) {
        private var updatedAt: OffsetDateTime = createdAt

        fun touch(at: OffsetDateTime) {
            updatedAt = at
        }

        fun updatedAtOf(): OffsetDateTime = updatedAt
    }

    enum class OnlyChoice { ONLY }

    class PrivateNullableOnlyEnumState(val id: String = "i") {
        private var choice: OnlyChoice? = OnlyChoice.ONLY

        fun clear() {
            choice = null
        }

        fun choiceOf(): OnlyChoice? = choice
    }

    // --- #9320 fixtures ---

    class MapContentNonNullState {
        @JsonInclude(content = JsonInclude.Include.NON_NULL)
        var labels: Map<String, String?> = emptyMap()
    }

    class MapContentNonEmptyState {
        @JsonInclude(content = JsonInclude.Include.NON_EMPTY)
        var labels: Map<String, String> = emptyMap()
    }

    class ListContentNullsSkipState {
        @JsonSetter(contentNulls = Nulls.SKIP)
        var items: List<String?> = emptyList()
    }

    class ListContentNullsAsEmptyState {
        @JsonSetter(contentNulls = Nulls.AS_EMPTY)
        var items: List<String?> = emptyList()
    }

    class MapContentNullsSkipState {
        @JsonSetter(contentNulls = Nulls.SKIP)
        var labels: Map<String, String?> = emptyMap()
    }

    class MapContentNullsAsEmptyState {
        @JsonSetter(contentNulls = Nulls.AS_EMPTY)
        var labels: Map<String, String?> = emptyMap()
    }

    class BridgedMapContentNonNullState(val id: String = "i", labels: Map<String, String?> = emptyMap()) {
        private var _labels: MutableMap<String, String?> = labels.toMutableMap()

        @get:JsonInclude(content = JsonInclude.Include.NON_NULL)
        val labels: Map<String, String?> get() = _labels
    }

    class BridgedListContentNullsSkipState(val id: String = "i") {
        private var _items: List<String?> = emptyList()

        @set:JsonSetter(contentNulls = Nulls.SKIP)
        var items: List<String?>
            get() = _items
            set(value) {
                _items = value
            }
    }

    class CustomContentFilterState {
        @JsonInclude(content = JsonInclude.Include.CUSTOM)
        var labels: Map<String, String?> = emptyMap()
    }

    class HarmlessNonNullContentConstraintsState {
        @JsonInclude(content = JsonInclude.Include.NON_NULL)
        var mapNonNull: Map<String, String> = emptyMap()

        @JsonInclude(content = JsonInclude.Include.NON_EMPTY)
        var listNonEmpty: List<String> = emptyList()

        @JsonSetter(contentNulls = Nulls.SKIP)
        var listNonNullSkip: List<String> = emptyList()

        @JsonSetter(contentNulls = Nulls.AS_EMPTY)
        var listNonNullAsEmpty: List<String> = emptyList()

        @JsonSetter(contentNulls = Nulls.SKIP)
        var mapNonNullSkip: Map<String, String> = emptyMap()

        @JsonSetter(contentNulls = Nulls.AS_EMPTY)
        var mapNonNullAsEmpty: Map<String, String> = emptyMap()
    }

    @Test
    fun `snapshot reload failures on required ctor and lateinit members are refused without false positives (#9290)`() {
        UnheldStateMembers.problems("s", RequiredCtorNonEmpty::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("note" to Why.PARTIAL_INCLUDE))
        complete(RequiredCtorNonEmpty::class.java).exceptionOrNull()
            .assert().isInstanceOf(IllegalStateException::class.java)

        UnheldStateMembers.problems("s", RequiredCtorNonDefault::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("retries" to Why.PARTIAL_INCLUDE))
        complete(RequiredCtorNonDefault::class.java).exceptionOrNull()
            .assert().isInstanceOf(IllegalStateException::class.java)

        UnheldStateMembers.problems("s", LateinitNonEmpty::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("note" to Why.PARTIAL_INCLUDE))
        complete(LateinitNonEmpty::class.java).exceptionOrNull()
            .assert().isInstanceOf(IllegalStateException::class.java)

        UnheldStateMembers.problems("s", AllowGettersLateinit::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("note" to Why.UNREAD))
        complete(AllowGettersLateinit::class.java).exceptionOrNull()
            .assert().isInstanceOf(IllegalStateException::class.java)

        complete(ClassLevelNonEmptyHarmlessTags::class.java).exceptionOrNull().assert().isNull()
        complete(GuardedInitBesideNonEmpty::class.java).exceptionOrNull().assert().isNull()
        complete(GuardedSetterBesideNonEmpty::class.java).exceptionOrNull().assert().isNull()
        complete(GuardedInitMapBesideNonEmpty::class.java).exceptionOrNull().assert().isNull()
        complete(GuardedSetterMapBesideNonEmpty::class.java).exceptionOrNull().assert().isNull()
        UnheldStateMembers.problems("s", NullableParamNonEmpty::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("note" to Why.PARTIAL_INCLUDE))
        complete(NullableParamNonEmpty::class.java).exceptionOrNull()
            .assert().isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `creator-backed and setter-backed private vars are checked for partial inclusion and null handling (#9291)`() {
        UnheldStateMembers.problems("s", CreatorBackedNonNull::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("_banner" to Why.PARTIAL_INCLUDE))
        UnheldStateMembers.problems("s", ClassLevelNonNullCreatorBacked::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("_banner" to Why.PARTIAL_INCLUDE))
        UnheldStateMembers.problems("s", SetterBackedNonNull::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("_banner" to Why.PARTIAL_INCLUDE))
        UnheldStateMembers.problems("s", SetterBackedSkipNull::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("_banner" to Why.NULLS_HANDLING))
        UnheldStateMembers.problems("s", MultiPropertyBridgedNonEmpty::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("_tags" to Why.PARTIAL_INCLUDE))
        UnheldStateMembers.problems("s", MultiPropertyBridgedNulls::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("_banner" to Why.NULLS_HANDLING))

        complete(HarmlessBridgedBesideNonEmpty::class.java).exceptionOrNull().assert().isNull()
    }

    @Test
    fun `concrete collections and maps are refused when snapshot loses values and accepted when harmless (#9292)`() {
        UnheldStateMembers.problems("s", NonEmptyConcreteCollections::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(
                mapOf(
                    "list" to Why.PARTIAL_INCLUDE,
                    "set" to Why.PARTIAL_INCLUDE,
                    "map" to Why.PARTIAL_INCLUDE,
                    "queue" to Why.PARTIAL_INCLUDE,
                ),
            )
        UnheldStateMembers.problems("s", NonEmptyNullableArrayList::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("tags" to Why.PARTIAL_INCLUDE))
        UnheldStateMembers.problems("s", UnseenConcreteCollections::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(
                mapOf(
                    "tags" to Why.UNSEEN,
                    "queue" to Why.UNSEEN,
                    "attrs" to Why.UNSEEN,
                ),
            )

        complete(HarmlessNonEmptyArrayDeque::class.java).exceptionOrNull().assert().isNull()
    }

    @Test
    fun `base private var shadowed by subclass JsonIgnore is attributed as UNSEEN while conflicting access stays IGNORED (#9227)`() {
        UnheldStateMembers.problems("s", ShadowedByIgnoredVal::class.java, WrittenModels())
            .assert().containsExactly(
                UnheldStateMembers.Found("s", ShadowedPrivateBase::class.java, "data", Why.UNSEEN),
            )
        UnheldStateMembers.problems("s", ShadowedByIgnoredVar::class.java, WrittenModels())
            .assert().containsExactlyInAnyOrder(
                UnheldStateMembers.Found("s", ShadowedByIgnoredVar::class.java, "data", Why.IGNORED),
                UnheldStateMembers.Found("s", ShadowedPrivateBase::class.java, "data", Why.UNSEEN),
            )
        // The base's private var, which no property of Jackson's reaches, in a state the probe cannot build (#9838).
        UnheldStateMembers.problems("s", StaticShadowedByIgnoredVal::class.java, WrittenModels())
            .assert().containsExactly(
                UnheldStateMembers.Found(
                    "s",
                    ShadowedPrivateBase::class.java,
                    "data",
                    Why.UNPROBED,
                    Int::class.javaPrimitiveType,
                ),
            )

        UnheldStateMembers.problems("s", ConflictingAccessState::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("secret" to Why.IGNORED))
        UnheldStateMembers.problems("s", StaticConflictingAccessState::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("secret" to Why.IGNORED))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probeBlindSpots9319")
    fun `states losing values on snapshot reload via generic erasure, value class, delegated var, or sample collision are refused (#9319)`(
        name: String,
        mutatedState: Any,
        valueOf: (Any) -> Any?,
        expectedMember: String,
        expectedWhy: String,
    ) {
        val back = runCatching { roundTrip(mutatedState) }
        (back.isFailure || valueOf(back.getOrThrow()) != valueOf(mutatedState)).assert()
            .describedAs("$name: real StateJson snapshot round trip loses mutated value")
            .isTrue()

        val problems = UnheldStateMembers.problems("s", mutatedState.javaClass, WrittenModels())
        problems.associate { it.name to it.why.name }.assert()
            .describedAs(name)
            .isEqualTo(mapOf(expectedMember to expectedWhy))
        complete(mutatedState.javaClass).exceptionOrNull().assert()
            .describedAs("$name: SchemaIntrospector.complete should refuse unheld state member")
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `generic held boxes and validated value class constructors are accepted without false refusal (#9319)`() {
        complete(StateWithGenericHeld::class.java).exceptionOrNull().assert().isNull()
        complete(ValidatedValueClassNonDefaultState::class.java).exceptionOrNull().assert().isNull()

        UnheldStateMembers.problems("s", StateWithUninstantiableGenericIgnored::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("payload" to Why.IGNORED_TYPE))
        UnheldStateMembers.problems("s", StateWithJavaGenericIgnored::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("payload" to Why.IGNORED_TYPE))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("contentConstraints9320")
    fun `states losing or mutating container entries via content inclusion or contentNulls are refused (#9320)`(
        name: String,
        mutatedState: Any,
        valueOf: (Any) -> Any?,
        expectedMember: String,
        expectedWhy: String,
    ) {
        val back = roundTrip(mutatedState)
        valueOf(back).assert()
            .describedAs("$name: real StateJson snapshot round trip loses or mutates container content")
            .isNotEqualTo(valueOf(mutatedState))

        UnheldStateMembers.problems("s", mutatedState.javaClass, WrittenModels())
            .associate { it.name to it.why.name }
            .assert().describedAs(name).isEqualTo(mapOf(expectedMember to expectedWhy))
        complete(mutatedState.javaClass).exceptionOrNull().assert()
            .describedAs("$name: SchemaIntrospector.complete should refuse content-level suppression/null handling")
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `non-nullable container element types under content NON_NULL or contentNulls are accepted without false refusal (#9320)`() {
        complete(HarmlessNonNullContentConstraintsState::class.java).exceptionOrNull().assert().isNull()
        UnheldStateMembers.problems("s", BridgedMapContentNonNullState::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("_labels" to Why.PARTIAL_INCLUDE))
        UnheldStateMembers.problems("s", BridgedListContentNullsSkipState::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("_items" to Why.NULLS_HANDLING))
        // @JsonInclude(CUSTOM) is refused outright by UnsupportedShapes rather than probed by UnheldStateMembers.
        UnheldStateMembers.problems("s", CustomContentFilterState::class.java, WrittenModels())
            .assert().isEmpty()
        complete(CustomContentFilterState::class.java).exceptionOrNull()?.message.orEmpty()
            .assert().contains("${CustomContentFilterState::class.java.name}#labels", "@JsonInclude(CUSTOM)")
        UnheldStateMembers.problems("s", GenericBox::class.java, WrittenModels())
            .assert().isEmpty()
        UnheldStateMembers.problems("s", JavaSnapshotProbeFixtures.JavaContentNullsState::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(
                mapOf(
                    "labels" to Why.PARTIAL_INCLUDE,
                    "items" to Why.NULLS_HANDLING,
                    "arrayItems" to Why.NULLS_HANDLING,
                    "rawIterable" to Why.NULLS_HANDLING,
                ),
            )
    }

    class Shelf(val label: String = "s") {
        var seen: Int = 0
    }

    class HoldsShelfAllowGetters(
        @field:JsonIgnoreProperties(value = ["seen"], allowGetters = true) val shelf: Shelf = Shelf(),
    )

    class HoldsShelfIgnored(
        @field:JsonIgnoreProperties("seen") val shelf: Shelf = Shelf(),
    )

    class HoldsShelfIncluded(
        @field:JsonIncludeProperties("label") val shelf: Shelf = Shelf(),
    )

    class HoldsShelfIncludedSeen(
        @field:JsonIncludeProperties("label", "seen") val shelf: Shelf = Shelf(),
    )

    class HoldsShelfAllowSetters(
        @field:JsonIgnoreProperties(value = ["seen"], allowSetters = true) val shelf: Shelf = Shelf(),
    )

    class HoldsShelfListAllowGetters(
        @field:JsonIgnoreProperties(value = ["seen"], allowGetters = true) val shelves: List<Shelf> = listOf(Shelf()),
    )

    @Test
    fun `holder-level @JsonIgnoreProperties and @JsonIncludeProperties leave held mutable vars unheld (#9195)`() {
        val allowGetters = HoldsShelfAllowGetters(Shelf().apply { seen = 7 })
        val allowGettersJson = StateJson.mapper.writeValueAsString(allowGetters)
        allowGettersJson.assert().contains("\"seen\":7")
        StateJson.mapper.readValue(allowGettersJson, HoldsShelfAllowGetters::class.java).shelf.seen.assert().isZero()
        UnheldStateMembers.problems("state", HoldsShelfAllowGetters::class.java, WrittenModels()).assert()
            .containsExactly(UnheldStateMembers.Found("state", Shelf::class.java, "seen", Why.UNREAD))

        val ignored = HoldsShelfIgnored(Shelf().apply { seen = 7 })
        val ignoredJson = StateJson.mapper.writeValueAsString(ignored)
        ignoredJson.assert().doesNotContain("seen")
        StateJson.mapper.readValue(ignoredJson, HoldsShelfIgnored::class.java).shelf.seen.assert().isZero()
        UnheldStateMembers.problems("state", HoldsShelfIgnored::class.java, WrittenModels()).assert()
            .containsExactly(UnheldStateMembers.Found("state", Shelf::class.java, "seen", Why.IGNORED))

        val included = HoldsShelfIncluded(Shelf().apply { seen = 7 })
        val includedJson = StateJson.mapper.writeValueAsString(included)
        includedJson.assert().doesNotContain("seen")
        StateJson.mapper.readValue(includedJson, HoldsShelfIncluded::class.java).shelf.seen.assert().isZero()
        UnheldStateMembers.problems("state", HoldsShelfIncluded::class.java, WrittenModels()).assert()
            .containsExactly(UnheldStateMembers.Found("state", Shelf::class.java, "seen", Why.EXCLUDED))

        val listAllowGetters = HoldsShelfListAllowGetters(listOf(Shelf().apply { seen = 7 }))
        val listJson = StateJson.mapper.writeValueAsString(listAllowGetters)
        StateJson.mapper.readValue(listJson, HoldsShelfListAllowGetters::class.java).shelves.single().seen.assert()
            .isZero()
        UnheldStateMembers.problems("state", HoldsShelfListAllowGetters::class.java, WrittenModels()).assert()
            .containsExactly(UnheldStateMembers.Found("state", Shelf::class.java, "seen", Why.UNREAD))

        // When @JsonIncludeProperties includes `seen`, the member is held; with allowSetters = true, UnwrittenReads owns it.
        UnheldStateMembers.problems("state", HoldsShelfIncludedSeen::class.java, WrittenModels()).assert().isEmpty()
        UnheldStateMembers.problems("state", HoldsShelfAllowSetters::class.java, WrittenModels()).assert().isEmpty()
        UnwrittenReads.problems(
            "state",
            HoldsShelfAllowSetters::class.java,
            UnwrittenReads.Writer.SNAPSHOT,
            WrittenModels()
        )
            .map { it.what }
            .assert()
            .containsExactly("shelf.seen, a setter of ${Shelf::class.java.name}")
    }

    companion object {
        private fun row(
            state: Any,
            member: String,
            why: Why,
            owner: Class<*> = state.javaClass,
            valueOf: (Any) -> Any?,
        ) = Arguments.of(state.javaClass.simpleName, state, valueOf, "${owner.name}#$member (${why.text})")

        @JvmStatic
        fun refused(): List<Arguments> = ignored() + unseenOrUnread() + held()

        /** Vals a sourcing function fills, what is added showing nowhere in Wow's JSON (#10405). */
        @JvmStatic
        fun filled(): List<Arguments> = filledKinds() + filledWithoutSample() + filledWhereHeld()

        private fun filledKinds(): List<Arguments> = listOf(
            row(IgnoredMutableList().also { it.seen += 1 }, "seen", Why.COLLECTION) { (it as IgnoredMutableList).seen },
            row(HiddenSet().also { it.refund("a") }, "refunded", Why.COLLECTION) { (it as HiddenSet).refundedOf() },
            row(HiddenInBase().also { it.refund("a") }, "refunded", Why.COLLECTION, HiddenSet::class.java) {
                (it as HiddenSet).refundedOf()
            },
            row(HoldsHiddenSet().also { it.held.refund("a") }, "refunded", Why.COLLECTION, HiddenSet::class.java) {
                (it as HoldsHiddenSet).held.refundedOf()
            },
            row(HiddenMap().also { it.count(Region.US, Line("a")) }, "counts", Why.COLLECTION) {
                (it as HiddenMap).countsOf()
            },
            row(HiddenArray().also { it.fill(1, 3) }, "slots", Why.COLLECTION) { (it as HiddenArray).slotsOf() },
            row(HiddenQueue().also { it.wait(Line("a")) }, "waiting", Why.COLLECTION) {
                (it as HiddenQueue).waitingOf()
            },
        )

        /** Of elements the build has no sample of, full, of equal samples, or of a type that hides what it is. */
        private fun filledWithoutSample(): List<Arguments> = listOf(
            row(HiddenIdMap().also { it.refund(LineId("line-1")) }, "refunded", Why.COLLECTION) {
                (it as HiddenIdMap).refundedOf()
            },
            row(HiddenIds().also { it.refund(LineId("line-1")) }, "refunded", Why.COLLECTION) {
                (it as HiddenIds).refundedOf()
            },
            row(HiddenFullSet().also { it.close(Region.EU) }, "open", Why.COLLECTION) {
                (it as HiddenFullSet).openOf()
            },
            row(HiddenCounters().also { it.count(0) }, "counters", Why.COLLECTION) {
                (it as HiddenCounters).countsOf()
            },
            row(HiddenAlias().also { it.refund("a") }, "refunded", Why.COLLECTION) { (it as HiddenAlias).refundedOf() },
            row(HiddenBound().also { it.refund("a") }, "refunded", Why.COLLECTION, HiddenOfBound::class.java) {
                (it as HiddenBound).refundedOf()
            },
        )

        /** Wherever a state holds the object they are in, and whatever its holder leaves out. */
        private fun filledWhereHeld(): List<Arguments> = listOf(
            row(HiddenInList().also { it.held[0].refund("a") }, "refunded", Why.COLLECTION, HiddenSet::class.java) {
                (it as HiddenInList).held[0].refundedOf()
            },
            row(
                HiddenInMap().also { it.held.getValue("a").refund("a") },
                "refunded",
                Why.COLLECTION,
                HiddenSet::class.java,
            ) {
                (it as HiddenInMap).held.getValue("a").refundedOf()
            },
            row(
                HiddenInOptional().also { it.held.get().refund("a") },
                "refunded",
                Why.COLLECTION,
                HiddenSet::class.java,
            ) {
                (it as HiddenInOptional).held.get().refundedOf()
            },
            row(
                HiddenInUnion().also { (it.held as HiddenKind.Filled).see("a") },
                "seen",
                Why.COLLECTION,
                HiddenKind.Filled::class.java,
            ) {
                ((it as HiddenInUnion).held as HiddenKind.Filled).seenOf()
            },
            row(HiddenTree().also { it.see("a") }, "seen", Why.COLLECTION) { (it as HiddenTree).seenOf() },
            row(HolderIncludesId().also { it.held.seen += "a" }, "seen", Why.COLLECTION, ShownSet::class.java) {
                (it as HolderIncludesId).held.seen
            },
            row(HolderIgnoresSet().also { it.held.seen += "a" }, "seen", Why.COLLECTION, ShownSet::class.java) {
                (it as HolderIgnoresSet).held.seen
            },
        )

        /** Members Jackson ignores, by each mark. */
        private fun ignored(): List<Arguments> = listOf(
            row(Vault().also { it.attempts = 3 }, "attempts", Why.IGNORED) { (it as Vault).attempts },
            row(GetterIgnored().also { it.seen = 3 }, "seen", Why.IGNORED) { (it as GetterIgnored).seen },
            row(SetterIgnored().also { it.seen = 3 }, "seen", Why.IGNORED) { (it as SetterIgnored).seen },
            row(FieldIgnored().also { it.seen = 3 }, "seen", Why.IGNORED) { (it as FieldIgnored).seen },
            row(ClassIgnored().also { it.seen = 3 }, "seen", Why.IGNORED) { (it as ClassIgnored).seen },
            row(SupertypeIgnored().also { it.seen = 3 }, "seen", Why.IGNORED) { (it as SupertypeIgnored).seen },
            row(IgnoredLateinit().also { it.seen = "set" }, "seen", Why.IGNORED) {
                (it as IgnoredLateinit).seenOrNull()
            },
            row(IgnoredDelegated().also { it.seen = 3 }, "seen", Why.IGNORED) { (it as IgnoredDelegated).seen },
        )

        /** Members Jackson does not see, members it writes and does not read back, @JsonIgnoreType and @JsonIncludeProperties (#9213). */
        private fun unseenOrUnread(): List<Arguments> = listOf(
            row(JvmFieldTransient().also { it.seen = 3 }, "seen", Why.TRANSIENT) { (it as JvmFieldTransient).seen },
            row(IgnoredTypeVar().also { it.hidden = Hidden("set") }, "hidden", Why.IGNORED_TYPE) {
                (it as IgnoredTypeVar).hidden.value
            },
            row(MxIncludePropertiesOnly().also { it.dropped = 3 }, "dropped", Why.EXCLUDED) {
                (it as MxIncludePropertiesOnly).dropped
            },
            row(PrivateVar().also { it.bump(3) }, "seen", Why.UNSEEN) { (it as PrivateVar).seenOf() },
            row(ReadOnlyVar().also { it.seen = 3 }, "seen", Why.UNREAD) { (it as ReadOnlyVar).seen },
            row(GettersAllowed().also { it.seen = 3 }, "seen", Why.UNREAD) { (it as GettersAllowed).seen },
            row(JavaUnheldState().also { it.bump(3) }, "count", Why.UNSEEN) { (it as JavaUnheldState).countOf() },
            row(JavaUnreadState().also { it.note("set") }, "note", Why.UNREAD) { (it as JavaUnreadState).note },
            row(AnyGetterOnly().also { it.extras = mapOf("a" to 1) }, "extras", Why.UNREAD) {
                (it as AnyGetterOnly).extras
            },
            row(JavaAnyGetterOnly().also { it.put("a", 1) }, "extras", Why.UNREAD) {
                (it as JavaAnyGetterOnly).extras
            },
            row(BackedList().also { it.add(Line("a")) }, "backing", Why.UNSEEN) {
                (it as BackedList).items.toList()
            },
            row(BackedCount().also { it.bump() }, "backing", Why.UNSEEN) { (it as BackedCount).count },
            row(BackedMap().also { it.put("a", 1) }, "backing", Why.UNSEEN) {
                (it as BackedMap).tags.toMap()
            },
        )

        /**
         * Members of the objects a state holds: a value, an unwrapped member's class, a list's element, a polymorphic
         * value's branch; an any-getter's map; a class beside an internal or a renamed var.
         */
        private fun held(): List<Arguments> = listOf(
            row(HoldsFigure().also { (it.figure as Circle).seen = 3 }, "seen", Why.IGNORED, Circle::class.java) {
                ((it as HoldsFigure).figure as Circle).seen
            },
            row(InternalBeside().also { it.seen = 3 }, "seen", Why.IGNORED) { (it as InternalBeside).seen },
            row(JvmNamedBeside().also { it.seen = 3 }, "seen", Why.IGNORED) { (it as JvmNamedBeside).seen },
            row(TransientBeside().also { it.seen = 3 }, "seen", Why.IGNORED) { (it as TransientBeside).seen },
            row(HoldsBox().also { it.box.seen = 3 }, "seen", Why.IGNORED, Box::class.java) {
                (it as HoldsBox).box.seen
            },
            row(UnwrapsInner().also { it.inner.seen = 3 }, "seen", Why.IGNORED, Inner::class.java) {
                (it as UnwrapsInner).inner.seen
            },
            row(ListsItems().also { it.items.single().seen = 3 }, "seen", Why.IGNORED, Item::class.java) {
                (it as ListsItems).items.single().seen
            },
        )

        private fun accepted(state: Any, valueOf: (Any) -> Any?): Arguments =
            Arguments.of(state.javaClass.simpleName, state, valueOf)

        @JvmStatic
        fun accepted(): List<Arguments> = ownMembers() + collections() + throughAccessors()

        /** Vals of a collection Wow's JSON shows and reads back, and those no snapshot has to hold. */
        private fun collections(): List<Arguments> = listOf(
            accepted(
                ShownCollections().also {
                    it.lines += Line("a")
                    it.tags += "a"
                },
            ) {
                (it as ShownCollections).let { shown -> shown.lines to shown.tags }
            },
            accepted(NotFilled()) { (it as NotFilled).allOf() },
            accepted(ShownIds().also { it.ids += LineId("line-1") }) { (it as ShownIds).ids },
            accepted(OverridingSet().also { it.seen += "a" }) { (it as OverridingSet).seen },
        )

        /** Members Wow's JSON writes and reads back through their own field, getter, setter or parameter. */
        private fun ownMembers(): List<Arguments> = listOf(
            accepted(PrivateSet().also { it.bump(3) }) { (it as PrivateSet).seen },
            accepted(InternalSet().also { it.seen = 3 }) { (it as InternalSet).seen },
            accepted(CreatorVar().also { it.seen = 3 }) { (it as CreatorVar).seen },
            accepted(UnwrappedVar().also { it.plain = Plain(3) }) { (it as UnwrappedVar).plain.seen },
            accepted(WrittenLateinit().also { it.seen = "set" }) { (it as WrittenLateinit).seen },
            accepted(Derived(3)) { listOf((it as Derived).initialized, it.doubled, it.shout) },
            accepted(TransientVar().also { it.seen = 3 }) { (it as TransientVar).seen },
            accepted(WrittenDelegated().also { it.seen = 3 }) { (it as WrittenDelegated).seen },
            accepted(
                JavaHeldState().apply {
                    rename("set")
                    label = "set"
                },
            ) {
                (it as JavaHeldState).let { held -> held.owner to held.label }
            },
            accepted(PrivateSetList().also { it.add(Line("a")) }) { (it as PrivateSetList).items },
            accepted(InternalAlone().also { it.region = "eu" }) { (it as InternalAlone).region },
        )

        /** Members a setter, a creator, an any-setter or a builder of no field of their own reads back. */
        private fun throughAccessors(): List<Arguments> = listOf(
            accepted(BackingProperty().also { it.seen = 3 }) { (it as BackingProperty).seen },
            accepted(AnyEntries().also { it.set("a", 1) }) { (it as AnyEntries).any() },
            accepted(BuiltVar("i").also { it.seen = 3 }) { (it as BuiltVar).seen },
            accepted(Account().also { it.deposit(3) }) { (it as Account).balance },
            accepted(JavaWallet(0).also { it.credit(3) }) { (it as JavaWallet).balance },
            accepted(JavaCountState().also { it.count = 3 }) { (it as JavaCountState).count },
        )

        @JvmStatic
        fun probeBlindSpots9319(): List<Arguments> =
            probeGenericAndValueClassCases9319() + probeCurrentAndNullableCases9319()

        private fun probeGenericAndValueClassCases9319(): List<Arguments> = listOf(
            Arguments.of(
                "GenericBox<SecretTag> erased by StateSnapshotProbe",
                StateWithGenericIgnored().also { it.box.payload = SecretTag("live") },
                { s: Any -> (s as StateWithGenericIgnored).box.payload },
                "payload",
                Why.IGNORED_TYPE.name,
            ),
            Arguments.of(
                "SubNonEmptyString erased generic field.type in StateRoundTripProbe",
                SubNonEmptyString().also { it.item = "" },
                { s: Any -> (s as SubNonEmptyString).item },
                "item",
                Why.PARTIAL_INCLUDE.name,
            ),
            Arguments.of(
                "ValueClassNonDefaultState unboxed int field.type in StateRoundTripProbe",
                ValueClassNonDefaultState().also { it.retries = RetryLimit(0) },
                { s: Any -> (s as ValueClassNonDefaultState).retries },
                "retries",
                Why.PARTIAL_INCLUDE.name,
            ),
            Arguments.of(
                "ValueClassNonEmptyState unboxed String field.type in StateRoundTripProbe",
                ValueClassNonEmptyState().also { it.banner = BannerText("") },
                { s: Any -> (s as ValueClassNonEmptyState).banner },
                "banner",
                Why.PARTIAL_INCLUDE.name,
            ),
            Arguments.of(
                "KotlinDurationNonDefaultState unboxed long field.type in StateRoundTripProbe",
                KotlinDurationNonDefaultState().also { it.timeout = Duration.ZERO },
                { s: Any -> (s as KotlinDurationNonDefaultState).timeout },
                "timeout",
                Why.PARTIAL_INCLUDE.name,
            ),
            Arguments.of(
                "DelegatedNonEmptyState ReadWriteProperty field.type in StateRoundTripProbe",
                DelegatedNonEmptyState().also { it.banner = "" },
                { s: Any -> (s as DelegatedNonEmptyState).banner },
                "banner",
                Why.PARTIAL_INCLUDE.name,
            ),
            Arguments.of(
                "DelegatedNonDefaultState ReadWriteProperty field.type in StateRoundTripProbe",
                DelegatedNonDefaultState().also { it.retries = 0 },
                { s: Any -> (s as DelegatedNonDefaultState).retries },
                "retries",
                Why.PARTIAL_INCLUDE.name,
            ),
            Arguments.of(
                "ValidatedIdNonNullState non-blank ctor sample",
                ValidatedIdNonNullState("i").also { it.banner = null },
                { s: Any -> (s as ValidatedIdNonNullState).banner },
                "banner",
                Why.PARTIAL_INCLUDE.name,
            ),
        )

        private fun probeCurrentAndNullableCases9319(): List<Arguments> = listOf(
            Arguments.of(
                "ClassNonDefaultRequiredCtor class-level NON_DEFAULT with required ctor",
                ClassNonDefaultRequiredCtor("i").also { it.retries = 0 },
                { s: Any -> (s as ClassNonDefaultRequiredCtor).retries },
                "retries",
                Why.PARTIAL_INCLUDE.name,
            ),
            Arguments.of(
                "NonDefaultJavaDateState Date(0L) omitted under NON_DEFAULT",
                NonDefaultJavaDateState().also { it.at = Date(0L) },
                { s: Any -> (s as NonDefaultJavaDateState).at },
                "at",
                Why.PARTIAL_INCLUDE.name,
            ),
            Arguments.of(
                "PrivateListFromRequiredCtor distinctKotlinContainer respects current",
                PrivateListFromRequiredCtor("i", listOf("a")).also { it.addTag("b") },
                { s: Any -> (s as PrivateListFromRequiredCtor).activeTagsOf() },
                "activeTags",
                Why.UNSEEN.name,
            ),
            Arguments.of(
                "PrivateSetFromRequiredCtor distinctKotlinContainer respects current",
                PrivateSetFromRequiredCtor("i", setOf("a")).also { it.addTag("b") },
                { s: Any -> (s as PrivateSetFromRequiredCtor).activeTagsOf() },
                "activeTags",
                Why.UNSEEN.name,
            ),
            Arguments.of(
                "PrivateMapFromRequiredCtor distinctKotlinMap respects current",
                PrivateMapFromRequiredCtor("i", mapOf("k" to "v")).also { it.putMeta("k2", "v2") },
                { s: Any -> (s as PrivateMapFromRequiredCtor).activeMetaOf() },
                "activeMeta",
                Why.UNSEEN.name,
            ),
            Arguments.of(
                "PrivateDataFromRequiredCtor distinctCustom respects current",
                PrivateDataFromRequiredCtor("i", Money(10, "USD")).also { it.credit(5) },
                { s: Any -> (s as PrivateDataFromRequiredCtor).balanceOf() },
                "currentBalance",
                Why.UNSEEN.name,
            ),
            Arguments.of(
                "PrivateOffsetDateTimeFromRequiredCtor scalar generator respects current",
                PrivateOffsetDateTimeFromRequiredCtor("i", OffsetDateTime.parse("2025-01-01T00:00:00Z"))
                    .also { it.touch(OffsetDateTime.parse("2026-01-01T00:00:00Z")) },
                { s: Any -> (s as PrivateOffsetDateTimeFromRequiredCtor).updatedAtOf() },
                "updatedAt",
                Why.UNSEEN.name,
            ),
            Arguments.of(
                "PrivateNullableOnlyEnumState Slot.nullable fallback in StateSnapshotProbe",
                PrivateNullableOnlyEnumState().also { it.clear() },
                { s: Any -> (s as PrivateNullableOnlyEnumState).choiceOf() },
                "choice",
                Why.UNSEEN.name,
            ),
        )

        @JvmStatic
        fun contentConstraints9320(): List<Arguments> = listOf(
            Arguments.of(
                "@JsonInclude(content = NON_NULL) on Map<String, String?>",
                MapContentNonNullState().also { it.labels = mapOf("k" to null) },
                { s: Any -> (s as MapContentNonNullState).labels },
                "labels",
                Why.PARTIAL_INCLUDE.name,
            ),
            Arguments.of(
                "@JsonInclude(content = NON_EMPTY) on Map<String, String>",
                MapContentNonEmptyState().also { it.labels = mapOf("k" to "") },
                { s: Any -> (s as MapContentNonEmptyState).labels },
                "labels",
                Why.PARTIAL_INCLUDE.name,
            ),
            Arguments.of(
                "@JsonSetter(contentNulls = SKIP) on List<String?>",
                ListContentNullsSkipState().also { it.items = listOf("a", null, "b") },
                { s: Any -> (s as ListContentNullsSkipState).items },
                "items",
                Why.NULLS_HANDLING.name,
            ),
            Arguments.of(
                "@JsonSetter(contentNulls = AS_EMPTY) on List<String?>",
                ListContentNullsAsEmptyState().also { it.items = listOf(null) },
                { s: Any -> (s as ListContentNullsAsEmptyState).items },
                "items",
                Why.NULLS_HANDLING.name,
            ),
            Arguments.of(
                "@JsonSetter(contentNulls = SKIP) on Map<String, String?>",
                MapContentNullsSkipState().also { it.labels = mapOf("k" to null) },
                { s: Any -> (s as MapContentNullsSkipState).labels },
                "labels",
                Why.NULLS_HANDLING.name,
            ),
            Arguments.of(
                "@JsonSetter(contentNulls = AS_EMPTY) on Map<String, String?>",
                MapContentNullsAsEmptyState().also { it.labels = mapOf("k" to null) },
                { s: Any -> (s as MapContentNullsAsEmptyState).labels },
                "labels",
                Why.NULLS_HANDLING.name,
            ),
        )
    }
}
