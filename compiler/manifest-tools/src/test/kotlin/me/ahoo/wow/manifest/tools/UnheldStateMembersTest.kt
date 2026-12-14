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
import me.ahoo.wow.manifest.tools.UnheldStateMembers.Why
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
import java.util.ArrayDeque
import java.util.LinkedList
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap
import kotlin.properties.Delegates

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

    /** A value its own deserializer reads whole: not looked into, though it loses its ignored var. */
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

    data class Line(val sku: String = "")

    /**
     * Backing properties: a private member behind a getter-only val. Wow's JSON (Jackson 3) uses no getter as a setter
     * (`USE_GETTERS_AS_SETTERS` is off), so it writes the val and reads none of it back, a collection's no more than a
     * scalar's: the var is refused, the val is not (the build cannot tell an evolve fills it) and loses as much.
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

    /** A val holding a mutable list Wow's JSON ignores: an evolve may fill it, and the build cannot tell. */
    class IgnoredMutableList(val id: String = "i") {
        @JsonIgnore
        val seen: MutableList<Int> = mutableListOf()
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
    fun `a private val list behind a getter-only val should build, though its snapshot loses what an evolve adds`() {
        complete(BackedValList::class.java).exceptionOrNull().assert().isNull()
        val state = BackedValList().also { it.add(Line("a")) }
        StateJson.mapper.writeValueAsString(state).assert().contains("\"items\":[{\"sku\":\"a\"}]")
        (roundTrip(state) as BackedValList).items.assert().isEmpty()
    }

    @Test
    fun `a val holding a mutable list Wow's JSON ignores should build, though its snapshot loses what an evolve adds`() {
        complete(IgnoredMutableList::class.java).exceptionOrNull().assert().isNull()
        val state = IgnoredMutableList().also { it.seen += 1 }
        (roundTrip(state) as IgnoredMutableList).seen.assert().isEmpty()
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
    fun `a value its own deserializer reads whole should not be looked into, though it loses its ignored var`() {
        complete(HoldsWholeTag::class.java).exceptionOrNull().assert().isNull()
        val state = HoldsWholeTag().also { it.tag.seen = 3 }
        (roundTrip(state) as HoldsWholeTag).tag.seen.assert().isEqualTo(0)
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
        UnheldStateMembers.problems("s", StaticShadowedByIgnoredVal::class.java, WrittenModels())
            .assert().isEmpty()

        UnheldStateMembers.problems("s", ConflictingAccessState::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("secret" to Why.IGNORED))
        UnheldStateMembers.problems("s", StaticConflictingAccessState::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("secret" to Why.IGNORED))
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
        fun accepted(): List<Arguments> = ownMembers() + throughAccessors()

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
    }
}
