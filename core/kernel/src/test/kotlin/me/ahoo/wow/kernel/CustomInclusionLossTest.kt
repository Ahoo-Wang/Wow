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
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonMerge
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.kernel.CustomInclusionsTest.Kept
import me.ahoo.wow.kernel.CustomInclusionsTest.Lossy
import me.ahoo.wow.kernel.CustomInclusionsTest.NoneText
import me.ahoo.wow.kernel.CustomInclusionsTest.Notes
import me.ahoo.wow.kernel.CustomInclusionsTest.NullNotes
import me.ahoo.wow.kernel.CustomInclusionsTest.NullUnfilteredValue
import me.ahoo.wow.kernel.CustomInclusionsTest.Plain
import me.ahoo.wow.kernel.CustomInclusionsTest.Role
import me.ahoo.wow.kernel.CustomInclusionsTest.UnknownRole
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.NopAnnotationIntrospector
import tools.jackson.databind.module.SimpleModule
import java.net.URI
import java.net.URL
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Each way Jackson asks a filter (`@JsonInclude(CUSTOM)`), on each of the minors the tests of this module run on: the
 * check has to see what the filter left out, and to say so only where the value does not come back.
 */
class CustomInclusionLossTest {
    data class NestedMaps(
        @get:JsonInclude(content = JsonInclude.Include.CUSTOM, contentFilter = NoneText::class)
        val byName: Map<String, Map<String, String>>,
    )

    data class NestedLists(
        @get:JsonInclude(content = JsonInclude.Include.CUSTOM, contentFilter = NoneText::class)
        val byName: Map<String, List<String>>,
    )

    data class Texts(
        @get:JsonInclude(content = JsonInclude.Include.CUSTOM, contentFilter = NoneText::class)
        val all: List<String>,
    )

    class OpenNotes {
        private val held: MutableMap<String, String> = linkedMapOf()

        @JsonAnyGetter
        @JsonInclude(content = JsonInclude.Include.CUSTOM, contentFilter = NoneText::class)
        fun all(): Map<String, String> = held

        @JsonAnySetter
        fun put(key: String, value: String) {
            held[key] = value
        }
    }

    /** No collection, and it gives its items anew each time it is asked. */
    class Repeatable(private val held: List<Lossy>) : Iterable<Lossy> {
        override fun iterator(): Iterator<Lossy> = held.iterator()
    }

    data class Repeated(val lines: Iterable<Lossy>)

    /** A getter alone, whose map what is read is merged into. */
    class Merged(private val backing: MutableMap<String, String> = linkedMapOf()) {
        @get:JsonMerge
        @get:JsonInclude(content = JsonInclude.Include.CUSTOM, contentFilter = NoneText::class)
        val notes: MutableMap<String, String> get() = backing
    }

    data class WriteOnly(
        val id: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = NoneText::class)
        val pin: String = "some",
    )

    data class Untyped(
        val value: Any?,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
        val role: Role = Role.UNKNOWN,
    )

    data class Zoned(val at: ZonedDateTime, val kept: Kept, val lossy: Lossy = Lossy("z"))

    data class TwoFilters(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
        val first: Role = Role.UNKNOWN,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
        val second: Role = Role.BUYER,
    )

    /** One mark for each property of the class. */
    @JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
    data class Marked(val id: String, val role: Role = Role.BUYER)

    /** Is not to be made as long as it is [isBroken]. */
    class FlakySerializer : ValueSerializer<String>() {
        init {
            require(!isBroken) { "not yet" }
        }

        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value)
        }

        companion object {
            @Volatile
            var isBroken = false
        }
    }

    data class Flaky(@get:JsonSerialize(using = FlakySerializer::class) val tag: String, val line: Lossy)
    data class InFlaky(val held: Flaky)

    /** Fails the first time it is asked of an inclusion. */
    private class FailingOnce : NopAnnotationIntrospector() {
        private var hasFailed = false

        override fun findPropertyInclusion(config: MapperConfig<*>, ann: Annotated): JsonInclude.Value {
            if (!hasFailed) {
                hasFailed = true
                throw IllegalArgumentException("not yet")
            }
            return JsonInclude.Value.empty()
        }
    }

    private val inclusions = CustomInclusions(StateJson.mapper)
    private val lost = Lossy("a", Role.UNKNOWN)
    private val region = ZonedDateTime.of(2026, 1, 2, 3, 4, 5, 0, ZoneId.of("Asia/Shanghai"))

    private fun refusal(value: Any, by: CustomInclusions = inclusions): String =
        assertThrows<Misuse.State> { by.requireHeld(value) }.message.orEmpty()

    /** Whether what Jackson itself stores of [value] reads back as another. */
    private fun isLost(value: Any): Boolean {
        val stored = StateJson.mapper.writeValueAsString(value)
        return !SameValues().areSame(value, StateJson.mapper.readValue(stored, value.javaClass))
    }

    private fun isRefused(value: Any): Boolean = inclusions.lossOf(value) != null

    @Test
    fun `a loss should be seen wherever Jackson asks a filter, whatever this minor filters`() {
        listOf(
            lost,
            Notes(mapOf("a" to "none")),
            NestedMaps(mapOf("a" to mapOf("b" to "none"))),
            NestedLists(mapOf("a" to listOf("none"))),
            Texts(listOf("none", "some")),
            NullNotes(mapOf("a" to null)),
            OpenNotes().apply { put("a", "none") },
            Merged(linkedMapOf("a" to "none")),
            Marked("a", Role.UNKNOWN),
        ).forEach { value ->
            isRefused(value).assert().describedAs("$value").isEqualTo(isLost(value))
        }
        // What both minors leave out.
        refusal(NestedMaps(mapOf("a" to mapOf("b" to "none")))).assert()
            .contains("${NestedMaps::class.java.name}#byName", NoneText::class.java.name)
        refusal(NullNotes(mapOf("a" to null))).assert().contains("${NullNotes::class.java.name}#byName")
        refusal(Merged(linkedMapOf("a" to "none"))).assert().contains("${Merged::class.java.name}#notes")
        refusal(Repeated(Repeatable(listOf(Lossy("b"), lost)))).assert().contains("${Lossy::class.java.name}#role")
    }

    @Test
    fun `what no filter leaves out should be written`() {
        listOf(
            NestedMaps(mapOf("a" to mapOf("b" to "some"))),
            NestedLists(mapOf("a" to listOf("some"))),
            Texts(listOf("some")),
            OpenNotes().apply { put("a", "some") },
            Merged(linkedMapOf("a" to "some")),
            Repeated(Repeatable(listOf(Lossy("a"), Lossy("b", Role.SELLER)))),
            // A mark with no filter of its own leaves no value out, a null neither.
            NullUnfilteredValue(null),
        ).forEach(inclusions::requireHeld)
    }

    @Test
    fun `a harmless omission beside what never reads back as itself should refuse nothing`() {
        // The region is not in the JSON, and an untyped value reads back as a map.
        isLost(Zoned(region, Kept("a"))).assert().isTrue()
        isLost(Untyped(Plain("a", emptyList(), null, 1.toBigDecimal()))).assert().isTrue()
        inclusions.requireHeld(Zoned(region, Kept("a")))
        inclusions.requireHeld(Untyped(Plain("a", emptyList(), null, 1.toBigDecimal())))
        inclusions.requireHeld(Untyped(region))
        refusal(Zoned(region, Kept("a"), lost)).assert().contains("${Lossy::class.java.name}#role")
            .doesNotContain("${Kept::class.java.name}#role")
        // Nothing gives the role back to a value read as a map.
        refusal(Untyped(lost, Role.BUYER)).assert().contains("${Lossy::class.java.name}#role")
    }

    @Test
    fun `the filter that loses a value should be named, not one that loses none`() {
        refusal(TwoFilters(Role.UNKNOWN, Role.UNKNOWN)).assert()
            .contains("${TwoFilters::class.java.name}#second", UnknownRole::class.java.name)
            .doesNotContain("#first")
        inclusions.requireHeld(TwoFilters(Role.UNKNOWN, Role.SELLER))
    }

    @Test
    fun `a mark of a class should be named by the class alone`() {
        refusal(Marked("a", Role.UNKNOWN)).assert()
            .contains("${Marked::class.java.name} (filter ${UnknownRole::class.java.name})")
            .doesNotContain("${Marked::class.java.name}#")
        inclusions.requireHeld(Marked("a"))
    }

    @Test
    fun `a write-only property should be asked where it is written`() {
        // No event's JSON holds it, whatever its filter says.
        inclusions.requireHeld(WriteOnly("a", "none"))
        val body = CustomInclusions(WowJson.builder().addModule(SettledCommands.WriteOnlyToo).build(), WowJson.mapper)
        refusal(WriteOnly("a", "none"), body).assert().contains("${WriteOnly::class.java.name}#pin")
        body.requireHeld(WriteOnly("a"))
    }

    class DomainRef : java.util.concurrent.atomic.AtomicReference<String>()
    sealed class GenericSealed<T>
    class SubInt(val count: Int) : GenericSealed<Int>()
    data class WithGenericSealed(val item: GenericSealed<String>)

    @Test
    fun `the JSON that is stored should tell, where it is not the writer's own`() {
        inclusions.lossOf(lost, """{"id":"a","role":"UNKNOWN"}""").assert().isNull()
        inclusions.lossOf(lost, """{"id":"a"}""").assert().isNotNull()
        inclusions.lossOf(lost, "no JSON").assert().isNotNull()
        inclusions.mayHoldFilter(DomainRef::class.java).assert().isTrue()
        inclusions.mayHoldFilter(WithGenericSealed::class.java).assert().isFalse()
    }

    @Test
    fun `a serializer that failed once should not hide the loss of the next value`() {
        val fresh = CustomInclusions(StateJson.mapper.rebuild().build())
        val value = InFlaky(Flaky("t", lost))
        FlakySerializer.isBroken = true
        try {
            // Its own writing tells of the failure.
            fresh.requireHeld(value)
        } finally {
            FlakySerializer.isBroken = false
        }
        refusal(value, fresh).assert().contains("${Lossy::class.java.name}#role")
        fresh.requireHeld(InFlaky(Flaky("t", Lossy("a"))))
    }

    class ValueFailingSerializer : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            throw IllegalStateException("bad value")
        }
    }

    data class ValueFailing(@get:JsonSerialize(using = ValueFailingSerializer::class) val tag: String, val line: Lossy)
    data class InValueFailing(val held: ValueFailing)

    class DropExplicitPort {
        override fun equals(other: Any?): Boolean = other is URL && other.toExternalForm() == "https://127.0.0.1:443/a"
        override fun hashCode(): Int = 0
    }

    data class LinkedUrl(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = DropExplicitPort::class)
        val link: URL = URI("https://127.0.0.1/a").toURL(),
    )

    class DropSecret {
        override fun equals(other: Any?): Boolean = other == "secret-draft"
        override fun hashCode(): Int = 0
    }

    data class WireTag(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = DropSecret::class)
        val label: String = "final",
    )

    enum class WireStatus(@get:JsonValue val wire: WireTag) {
        DRAFT(WireTag("secret-draft")),
        FINAL(WireTag("final")),
        ;

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(wire: WireTag): WireStatus = entries.first { it.wire == wire }
        }
    }

    data class StatusEvent(val status: WireStatus)

    class FailThenOmitFilter {
        @Suppress("ExceptionRaisedInUnexpectedLocation")
        override fun equals(other: Any?): Boolean {
            if (other != "drop") return false
            if (shouldThrow) {
                shouldThrow = false
                throw IllegalArgumentException("first check")
            }
            return true
        }

        override fun hashCode(): Int = 0

        companion object {
            @Volatile
            var shouldThrow = false
        }
    }

    data class FlakyFiltered(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = FailThenOmitFilter::class)
        val label: String = "some",
    )

    data class PlainIterable(val lines: Iterable<String>)

    enum class OpWithBody {
        PLUS {
            override fun sign(): String = "+"
        },
        ;

        abstract fun sign(): String
    }

    data class WithEnums(val unit: java.util.concurrent.TimeUnit, val op: OpWithBody)

    class DropUpperEscape {
        override fun equals(other: Any?): Boolean = other is URI && other.toString() == "/a%2Fb"
        override fun hashCode(): Int = 0
    }

    data class LinkedUri(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = DropUpperEscape::class)
        val path: URI = URI.create("/a%2fb"),
    )

    @JvmInline
    value class UnboxedTag(val raw: String) {
        @JsonValue
        fun toWire(): WireTag = WireTag(raw)

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(wire: WireTag): UnboxedTag = UnboxedTag(wire.label)
        }
    }

    data class UnboxedTagEvent(val tag: UnboxedTag)
    data class PlainZoneIterable(val zones: Iterable<ZoneId>)
    data class Imported(val names: Iterable<String>, val attrs: Map<String, Any?>)
    data class WithTimeZones(val zones: Iterable<java.util.TimeZone>)
    class PassThenOmit {
        override fun equals(other: Any?): Boolean {
            if (other != "keep-me") return false
            return ++calls > 1
        }

        override fun hashCode(): Int = 0

        companion object {
            @Volatile
            var calls = 0
        }
    }

    data class FlipFiltered(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = PassThenOmit::class)
        val label: String = "default",
    )

    @Test
    fun `a look at a class that fails should prove nothing and not be kept`() {
        val failing = object : SimpleModule("failing-once") {
            override fun setupModule(context: SetupContext) {
                super.setupModule(context)
                context.insertAnnotationIntrospector(FailingOnce())
            }
        }
        val asked = CustomInclusions(StateJson.mapper.rebuild().addModule(failing).build())
        asked.mayHoldFilter(Plain::class.java).assert().isTrue()
        asked.mayHoldFilter(Plain::class.java).assert().isFalse()
        // A JacksonException during mayHoldFilter proves nothing and is not cached.
        val jacksonFailing = object : SimpleModule("jackson-failing-once") {
            override fun setupModule(context: SetupContext) {
                super.setupModule(context)
                context.insertAnnotationIntrospector(
                    object : NopAnnotationIntrospector() {
                        private var failed = false
                        override fun findPropertyInclusion(config: MapperConfig<*>, ann: Annotated): JsonInclude.Value {
                            if (!failed) {
                                failed = true
                                throw tools.jackson.databind.DatabindException.from(
                                    null as tools.jackson.core.JsonParser?,
                                    "boom",
                                )
                            }
                            return JsonInclude.Value.empty()
                        }
                    },
                )
            }
        }
        val jacksonAsked = CustomInclusions(StateJson.mapper.rebuild().addModule(jacksonFailing).build())
        jacksonAsked.mayHoldFilter(Plain::class.java).assert().isTrue()
        jacksonAsked.mayHoldFilter(Plain::class.java).assert().isFalse()
        // A value-time failure below a property clears no caches and leaves the writing to report it.
        inclusions.requireHeld(InValueFailing(ValueFailing("x", lost)))
        // A transient introspector failure during unfiltered writing retries and still refuses a lossy value.
        var failWrite = false
        val failingOnWrite = object : SimpleModule("failing-on-write") {
            override fun setupModule(context: SetupContext) {
                super.setupModule(context)
                context.insertAnnotationIntrospector(
                    object : NopAnnotationIntrospector() {
                        override fun findPropertyInclusion(config: MapperConfig<*>, ann: Annotated): JsonInclude.Value {
                            if (failWrite) {
                                failWrite = false
                                require(false) { "write-time boom" }
                            }
                            return JsonInclude.Value.empty()
                        }
                    },
                )
            }
        }
        val writeAsked = CustomInclusions(StateJson.mapper.rebuild().addModule(failingOnWrite).build())
        writeAsked.mayHoldFilter(Lossy::class.java).assert().isTrue()
        failWrite = true
        writeAsked.lossOf(lost, "{}").assert().isNotNull()

        // An IllegalArgumentException during reader lookup in readOf is caught and treated as unreadable.
        val failingRead = object : SimpleModule("failing-on-read") {
            override fun setupModule(context: SetupContext) {
                super.setupModule(context)
                context.insertAnnotationIntrospector(
                    object : NopAnnotationIntrospector() {
                        override fun findCreatorAnnotation(
                            config: MapperConfig<*>,
                            a: Annotated,
                        ): JsonCreator.Mode? {
                            require(false) { "read-time boom" }
                            return null
                        }
                    },
                )
            }
        }
        val readAsked = CustomInclusions(StateJson.mapper, StateJson.mapper.rebuild().addModule(failingRead).build())
        readAsked.lossOf(lost, "{}").assert().isNotNull()

        // Non-boxer converter instances and unknown converter descriptors conservatively return mayHoldFilter = true.
        val customConvModule = object : SimpleModule("custom-conv") {
            override fun setupModule(context: SetupContext) {
                super.setupModule(context)
                context.insertAnnotationIntrospector(
                    object : NopAnnotationIntrospector() {
                        override fun findSerializationConverter(config: MapperConfig<*>, a: Annotated): Any? = when {
                            a.name.lowercase().contains("id") ->
                                object : tools.jackson.databind.util.StdConverter<String, String>() {
                                    override fun convert(value: String): String = value
                                }
                            a.name.lowercase().contains("lines") -> "descriptor"
                            else -> null
                        }
                    },
                )
            }
        }
        val convAsked = CustomInclusions(StateJson.mapper.rebuild().addModule(customConvModule).build())
        convAsked.mayHoldFilter(Plain::class.java).assert().isTrue()
        convAsked.mayHoldFilter(PlainIterable::class.java).assert().isTrue()
    }

    @Test
    fun `url text, json-value enums, transient filter failures, and single-pass iterables should be guarded`() {
        refusal(LinkedUrl(URI("https://127.0.0.1:443/a").toURL())).assert()
            .contains("${LinkedUrl::class.java.name}#link")
        inclusions.requireHeld(LinkedUrl(URI("https://127.0.0.1/a").toURL()))

        inclusions.mayHoldFilter(StatusEvent::class.java).assert().isTrue()
        refusal(StatusEvent(WireStatus.DRAFT)).assert().contains("${WireTag::class.java.name}#label")
        inclusions.requireHeld(StatusEvent(WireStatus.FINAL))
        inclusions.mayHoldFilter(WithEnums::class.java).assert().isFalse()
        inclusions.mayHoldFilter(OpWithBody.PLUS.javaClass).assert().isFalse()

        FailThenOmitFilter.shouldThrow = true
        try {
            refusal(FlakyFiltered("drop")).assert().contains("${FlakyFiltered::class.java.name}#label")
        } finally {
            FailThenOmitFilter.shouldThrow = false
        }

        // Plain Iterable<String> has no reachable filter, so a single-pass iterator is never drained before encode.
        inclusions.mayHoldFilter(PlainIterable::class.java).assert().isFalse()
        val once = listOf("a", "b").iterator()
        val singlePass = PlainIterable(Iterable { once })
        inclusions.requireHeld(singlePass)
        StateJson.mapper.writeValueAsString(singlePass).assert().isEqualTo("""{"lines":["a","b"]}""")

        // Single-pass Iterable<Lossy> cannot be verified across two writings, so it is refused rather than emptied.
        val lossyOnce = listOf(Lossy("a")).iterator()
        refusal(Repeated(Iterable { lossyOnce })).assert().contains(Repeated::class.java.name)

        // URI raw escape spelling is preserved; ZoneId iterable is filter-free; unboxed @JsonValue value class checked.
        refusal(LinkedUri(URI.create("/a%2Fb"))).assert().contains("${LinkedUri::class.java.name}#path")
        inclusions.requireHeld(LinkedUri(URI.create("/a%2fb")))
        inclusions.mayHoldFilter(PlainZoneIterable::class.java).assert().isFalse()
        val zoneOnce = listOf(ZoneId.of("UTC"), ZoneId.of("Asia/Shanghai")).iterator()
        val zoneEvent = PlainZoneIterable(Iterable { zoneOnce })
        inclusions.requireHeld(zoneEvent)
        StateJson.mapper.writeValueAsString(zoneEvent).assert().contains("Asia/Shanghai")
        inclusions.mayHoldFilter(UnboxedTagEvent::class.java).assert().isTrue()
        refusal(UnboxedTagEvent(UnboxedTag("secret-draft"))).assert().contains("${WireTag::class.java.name}#label")
        inclusions.requireHeld(UnboxedTagEvent(UnboxedTag("final")))

        // Historical re-encoding (e.g. sink publishing an older revision) via EventCodec.encode must not throw.
        val model = aggregate<Plain>("shop", "item") {
            initial { Plain("1", emptyList(), null, java.math.BigDecimal.ZERO) }
            evolve<Lossy> { }
        }
        val codec = EventCodec()
        codec.encode(model, lost).body.assert().isEqualTo("""{"id":"a"}""")
        assertThrows<Misuse.State> { codec.settledEvents(model, listOf(lost)) }

        // Single-pass iterables beside open members or TimeZone keep all elements on both fresh and warm codecs.
    }

    @Test
    fun `single-pass iterables beside open members and unstable filters should keep verified bodies`() {
        val iterModel = aggregate<Plain>("shop", "iter") {
            initial { Plain("1", emptyList(), null, java.math.BigDecimal.ZERO) }
            evolve<Imported> { }
            evolve<WithTimeZones> { }
            evolve<FlipFiltered> { }
            evolve<Lossy> { }
        }
        val freshCodec = EventCodec()
        val imported1 = Imported(Iterable { listOf("a", "b").iterator() }, mapOf("k" to "v"))
        val settled1 = freshCodec.settledEvents(iterModel, listOf(imported1))
        freshCodec.encode(iterModel, settled1.single()).body.assert().contains(""""a","b"""")
        val tzEvent = WithTimeZones(Iterable { listOf(java.util.TimeZone.getTimeZone("UTC")).iterator() })
        val settledTz = freshCodec.settledEvents(iterModel, listOf(tzEvent))
        freshCodec.encode(iterModel, settledTz.single()).body.assert().contains("UTC")
        // Warm the codec's marks cache, then verify another single-pass iterable still keeps all elements.
        assertThrows<Misuse.State> { freshCodec.settledEvents(iterModel, listOf(lost)) }
        val imported2 = Imported(Iterable { listOf("x", "y").iterator() }, mapOf("k" to "v"))
        val settled2 = freshCodec.settledEvents(iterModel, listOf(imported2))
        freshCodec.encode(iterModel, settled2.single()).body.assert().contains(""""x","y"""")
        // A filter that changes answer between writes cannot slip an unchecked body into encode.
        PassThenOmit.calls = 0
        val flip = FlipFiltered("keep-me")
        val settledFlip = freshCodec.settledEvents(iterModel, listOf(flip))
        freshCodec.encode(iterModel, settledFlip.single()).body.assert().contains("keep-me")

        // Exercise verifiedTextOf on arrays, broken serializers, and throwing filters.
        inclusions.verifiedTextOf(CustomInclusionsTest.Arrayed(arrayOf(Lossy("a")))).second.assert().isNotNull()
        inclusions.verifiedTextOf(CustomInclusionsTest.BrokenSerializer("a")).second.assert().isNull()
        FailThenOmitFilter.shouldThrow = true
        try {
            assertThrows<Misuse.State> { inclusions.verifiedTextOf(FlakyFiltered("drop")) }
        } finally {
            FailThenOmitFilter.shouldThrow = false
        }
    }
}
