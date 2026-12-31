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

package me.ahoo.wow.query.mask

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonRawValue
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize
import java.math.BigDecimal
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.MonthDay
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.time.YearMonth
import java.time.ZonedDateTime
import java.util.UUID

/**
 * Holds what the node's own codec writes to what the generated schema says of it (#7827), by the masks a writer takes
 * ([PayloadMasks.stateMaskOf], [PayloadMasks.eventMaskOf]): a value of the schema's shape is unchanged, answered null,
 * so its text is written as it is; what Wow's JSON writes otherwise (an undeclared getter, a renamed property, a type
 * id, a value of another kind) is left out; and a sensitive value is masked, a write-only one removed.
 */
class CodecConformanceTest {
    enum class Status { OPEN, CLOSED }

    enum class BodyEnum {
        A {
            override fun tag(): String = "a"
        },
        ;

        abstract fun tag(): String
    }

    @JsonFormat(shape = JsonFormat.Shape.NUMBER)
    enum class NumericEnum { FIRST }

    @JsonFormat(shape = JsonFormat.Shape.SCALAR)
    enum class ScalarFormattedEnum { ONE }

    @JsonFormat(shape = JsonFormat.Shape.STRING)
    enum class StringFormattedEnum { ONE }

    data class Nested(val label: String, val qty: Int)

    data class FullClosedState(
        val owner: String,
        val active: Boolean,
        val b: Byte,
        val s: Short,
        val i: Int,
        val l: Long,
        val f: Float,
        val d: Double,
        val c: Char,
        val id: UUID,
        val uri: URI,
        val raw: ByteArray,
        val status: Status,
        val scalarEnum: ScalarFormattedEnum,
        val stringEnum: StringFormattedEnum,
        val instant: Instant,
        val localDate: LocalDate,
        val localTime: LocalTime,
        val localDateTime: LocalDateTime,
        val offsetDateTime: OffsetDateTime,
        val offsetTime: OffsetTime,
        val zonedDateTime: ZonedDateTime,
        val monthDay: MonthDay,
        val yearMonth: YearMonth,
        val duration: Duration,
        val ints: IntArray,
        val longs: LongArray,
        val shorts: ShortArray,
        val floats: FloatArray,
        val doubles: DoubleArray,
        val flags: BooleanArray,
        val tags: Array<String>,
        val items: Array<Nested>,
        val nested: Nested,
    )

    data class PlainEvent(val amount: Long, val note: String)

    data class SensitiveState(val owner: String, val phone: String)

    data class WithExtraGetter(val owner: String) {
        val computed: String get() = "undeclared"
    }

    data class RenamedProperty(@param:JsonProperty("renamed") val owner: String)

    class WithAnyGetter(val owner: String, private val extras: Map<String, Any?> = emptyMap()) {
        @JsonAnyGetter
        fun extras(): Map<String, Any?> = extras
    }

    class WithJsonValue(private val raw: String) {
        @JsonValue
        fun value(): String = raw
    }

    @JvmInline
    value class InlineBean(val nested: Nested)

    data class HoldsInlineBean(val bean: InlineBean)

    data class HoldsUnwrapped(@field:JsonUnwrapped val nested: Nested)

    data class HoldsRawValue(@field:JsonRawValue val payload: String)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    data class PolymorphicRoot(val owner: String)

    data class HoldsPolymorphicProp(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
        val nested: Nested,
    )

    class CustomStringSerializer : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNumber(value.length)
        }
    }

    @JsonSerialize(using = CustomBeanSerializer::class)
    data class CustomSerializedBean(val owner: String)

    class CustomBeanSerializer : ValueSerializer<CustomSerializedBean>() {
        override fun serialize(value: CustomSerializedBean, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.owner)
        }
    }

    data class CustomPropSerializerBean(
        @field:JsonSerialize(using = CustomStringSerializer::class)
        val owner: String,
    )

    data class CustomArrayElementBean(
        @field:JsonSerialize(contentUsing = CustomStringSerializer::class)
        val tags: Array<String>,
    )

    data class StringFormattedLong(@field:JsonFormat(shape = JsonFormat.Shape.STRING) val count: Long)

    data class NumberFormattedEnumProp(@field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val status: Status)

    data class NumberFormattedInstant(@field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val at: Instant)

    data class NumberFormattedDuration(@field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val dur: Duration)

    data class HoldsNumericEnum(val status: NumericEnum)

    data class HoldsBodyEnum(val status: BodyEnum)

    interface SomeInterface {
        val owner: String
    }

    data class SecretItem(override val owner: String, val secret: String) : SomeInterface

    data class HoldsInterface(val item: SomeInterface)

    data class HoldsAny(val item: Any)

    data class HoldsList(val items: List<String>)

    data class HoldsMap(val entries: Map<String, String>)

    data class HoldsBigDecimal(val amount: BigDecimal)

    data class HoldsJsonNode(val node: JsonNode)

    data class CyclicNode(val name: String, val next: CyclicNode?)

    data class PlainArrayHolder(val ints: IntArray, val tags: Array<String>)

    data class EnumArrayHolder(val statuses: Array<Status>)

    data class CharArrayHolder(val chars: CharArray)

    data class UnwrappedSingleStringArray(
        @field:JsonFormat(with = [JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED])
        val tags: Array<String>,
    )

    data class UnwrappedSingleIntArray(
        @field:JsonFormat(with = [JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED])
        val ints: IntArray,
    )

    data class PolymorphicArrayElements(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "@type")
        val items: Array<Nested>,
    )

    data class OpenExtraHolder(val known: String, val extra: Int)

    private val type = AggregateType("shop", "order")

    private fun manifestOf(
        stateSchema: Map<String, Any?>,
        eventSchema: Map<String, Any?> = objectOf("amount" to INT, "note" to STRING),
    ): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                type.context,
                aggregates = listOf(
                    AggregateManifest(
                        type.name,
                        state = StateManifest(Manifest.schemaRef("State")),
                        events = listOf(EventManifest("PlainEvent", schema = Manifest.schemaRef("Event"))),
                    ),
                ),
            ),
        ),
        defs = mapOf("State" to stateSchema, "Event" to eventSchema, "Nested" to NESTED),
    )

    private fun treeOf(value: Any): JsonNode = StateJson.mapper.readTree(StateJson.mapper.writeValueAsString(value))

    private fun json(text: String): JsonNode = StateJson.mapper.readTree(text)

    /**
     * What the mask of states of [schema] answers for [state], as the node's codec writes it; null when that changed
     * nothing, or there is nothing to mask.
     */
    private fun maskedState(schema: Map<String, Any?>, state: Any, revealsDisplay: Boolean = false): JsonNode? =
        PayloadMasks(manifestOf(schema)).stateMaskOf(type, revealsDisplay)?.invoke(treeOf(state))

    /** What the mask of the event `PlainEvent` of [schema] answers for [body], as [maskedState] does for a state. */
    private fun maskedEvent(schema: Map<String, Any?>, body: JsonNode, revealsDisplay: Boolean = false): JsonNode? =
        PayloadMasks(manifestOf(emptyMap(), schema)).eventMaskOf(type, "shop.order.PlainEvent", revealsDisplay)
            ?.invoke(body)

    private fun assertUnchanged(schema: Map<String, Any?>, state: Any) {
        maskedState(schema, state).assert().describedAs("${state.javaClass.simpleName} by $schema").isNull()
        maskedEvent(schema, treeOf(state)).assert().describedAs("${state.javaClass.simpleName} as an event").isNull()
    }

    private fun assertMasked(schema: Map<String, Any?>, state: Any, expected: String) {
        maskedState(schema, state).assert().describedAs("${state.javaClass.simpleName} by $schema")
            .isEqualTo(json(expected))
        maskedEvent(schema, treeOf(state)).assert().describedAs("${state.javaClass.simpleName} as an event")
            .isEqualTo(json(expected))
    }

    private fun fullClosedStateSchema(): Map<String, Any?> = objectOf(
        "owner" to STRING,
        "active" to BOOLEAN,
        "b" to INT,
        "s" to INT,
        "i" to INT,
        "l" to INT,
        "f" to NUMBER,
        "d" to NUMBER,
        "c" to STRING,
        "id" to STRING,
        "uri" to STRING,
        "raw" to STRING,
        "status" to STRING,
        "scalarEnum" to STRING,
        "stringEnum" to STRING,
        "instant" to STRING,
        "localDate" to STRING,
        "localTime" to STRING,
        "localDateTime" to STRING,
        "offsetDateTime" to STRING,
        "offsetTime" to STRING,
        "zonedDateTime" to STRING,
        "monthDay" to STRING,
        "yearMonth" to STRING,
        "duration" to STRING,
        "ints" to arrayOfItems(INT),
        "longs" to arrayOfItems(INT),
        "shorts" to arrayOfItems(INT),
        "floats" to arrayOfItems(NUMBER),
        "doubles" to arrayOfItems(NUMBER),
        "flags" to arrayOfItems(BOOLEAN),
        "tags" to arrayOfItems(STRING),
        "items" to arrayOfItems(NESTED_REF),
        "nested" to NESTED_REF,
    )

    private fun fullClosedStateSample(): FullClosedState = FullClosedState(
        owner = "alice",
        active = true,
        b = 1,
        s = 2,
        i = 3,
        l = 4L,
        f = Float.NaN,
        d = Double.POSITIVE_INFINITY,
        c = 'x',
        id = UUID.randomUUID(),
        uri = URI.create("https://example.com"),
        raw = byteArrayOf(1, 2, 3),
        status = Status.OPEN,
        scalarEnum = ScalarFormattedEnum.ONE,
        stringEnum = StringFormattedEnum.ONE,
        instant = Instant.parse("2026-01-02T03:04:05Z"),
        localDate = LocalDate.parse("2026-01-02"),
        localTime = LocalTime.parse("03:04:05"),
        localDateTime = LocalDateTime.parse("2026-01-02T03:04:05"),
        offsetDateTime = OffsetDateTime.parse("2026-01-02T03:04:05+08:00"),
        offsetTime = OffsetTime.parse("03:04:05+08:00"),
        zonedDateTime = ZonedDateTime.parse("2026-01-02T03:04:05+08:00"),
        monthDay = MonthDay.of(1, 2),
        yearMonth = YearMonth.of(2026, 1),
        duration = Duration.ofMinutes(5),
        ints = intArrayOf(1),
        longs = longArrayOf(2L),
        shorts = shortArrayOf(3),
        floats = floatArrayOf(1.5f),
        doubles = doubleArrayOf(2.5),
        flags = booleanArrayOf(true),
        tags = arrayOf("a"),
        items = arrayOf(Nested("n", 1)),
        nested = Nested("m", 2),
    )

    @Test
    fun `a closed unmasked state and event of every scalar, time, enum, array and nested type stay as they are`() {
        assertUnchanged(fullClosedStateSchema(), fullClosedStateSample())
        maskedEvent(objectOf("amount" to INT, "note" to STRING), treeOf(PlainEvent(99L, "ok"))).assert().isNull()
    }

    @Test
    fun `a type the Manifest does not have, an empty schema and a framework event need no mask`() {
        val masks = PayloadMasks(manifestOf(objectOf("owner" to STRING)))
        masks.stateMaskOf(AggregateType("shop", "other"), revealsDisplay = false).assert().isNull()
        masks.eventMaskOf(type, Lifecycle.OWNER_TRANSFERRED, revealsDisplay = false).assert().isNull()
        PayloadMasks.NONE.eventMaskOf(type, "Unknown", revealsDisplay = false).assert().isNull()

        val unconstrained = PayloadMasks(manifestOf(emptyMap(), eventSchema = emptyMap()))
        unconstrained.stateMaskOf(type, revealsDisplay = false).assert().isNull()
        unconstrained.eventMaskOf(type, "PlainEvent", revealsDisplay = false).assert().isNull()
    }

    @Test
    fun `an unknown event is masked whole, and a schedule's command of an unknown type too`() {
        val masks = PayloadMasks(manifestOf(objectOf("owner" to STRING)))
        val unknown = checkNotNull(masks.eventMaskOf(type, "Unknown", revealsDisplay = true))
        checkNotNull(unknown(treeOf(PlainEvent(1L, "secret")))).isNull.assert().isTrue()

        val scheduled = checkNotNull(masks.eventMaskOf(type, Schedules.SCHEDULE_SET, revealsDisplay = true))
        scheduled(json("""{"commandType":"shop.order.Unknown","command":{"note":"secret"}}""")).assert()
            .isEqualTo(json("""{"commandType":"shop.order.Unknown","command":null}"""))
    }

    @Test
    fun `a DISPLAY value is masked unless revealed, a CONFIDENTIAL one always`() {
        val state = SensitiveState("alice", PHONE)
        fun sensitive(level: String) = objectOf(
            "owner" to STRING,
            "phone" to mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to level)),
        )

        listOf(
            maskedState(sensitive("display"), state),
            maskedEvent(sensitive("display"), treeOf(state)),
            maskedState(sensitive("confidential"), state),
            maskedEvent(sensitive("confidential"), treeOf(state)),
            maskedState(sensitive("confidential"), state, revealsDisplay = true),
            maskedEvent(sensitive("confidential"), treeOf(state), revealsDisplay = true),
        ).forEach { masked ->
            val written = checkNotNull(masked)
            written["owner"].stringValue().assert().isEqualTo("alice")
            written.toString().assert().doesNotContain(PHONE)
        }

        maskedState(sensitive("display"), state, revealsDisplay = true).assert().isNull()
        maskedEvent(sensitive("display"), treeOf(state), revealsDisplay = true).assert().isNull()
    }

    @Test
    fun `a write-only property is removed`() {
        val writeOnly = objectOf("owner" to STRING, "phone" to mapOf("type" to "string", "writeOnly" to true))
        assertMasked(writeOnly, SensitiveState("alice", PHONE), """{"owner":"alice"}""")
        maskedState(writeOnly, SensitiveState("alice", PHONE), revealsDisplay = true).assert()
            .isEqualTo(json("""{"owner":"alice"}"""))
    }

    @Test
    fun `an undeclared getter, a renamed property, an any-getter's entry and a type id are left out`() {
        val ownerOnly = objectOf("owner" to STRING)
        assertMasked(ownerOnly, WithExtraGetter("alice"), """{"owner":"alice"}""")
        assertMasked(ownerOnly, RenamedProperty("alice"), "{}")
        assertMasked(ownerOnly, WithAnyGetter("alice", mapOf("extra" to "secret")), """{"owner":"alice"}""")
        assertMasked(ownerOnly, PolymorphicRoot("alice"), """{"owner":"alice"}""")
        assertUnchanged(ownerOnly, WithAnyGetter("alice"))

        assertMasked(
            objectOf("nested" to NESTED_REF),
            HoldsPolymorphicProp(Nested("n", 1)),
            """{"nested":{"label":"n","qty":1}}""",
        )
        assertMasked(
            objectOf("items" to arrayOfItems(NESTED_REF)),
            PolymorphicArrayElements(arrayOf(Nested("n", 1))),
            """{"items":[{"label":"n","qty":1}]}""",
        )
        // The generated schema declares the property; the codec writes what it holds beside it.
        assertMasked(objectOf("nested" to NESTED_REF), HoldsUnwrapped(Nested("n", 1)), "{}")
    }

    @Test
    fun `a value held as an interface answers what the interface's schema declares alone`() {
        val item = objectOf("item" to objectOf("owner" to STRING))
        assertMasked(item, HoldsInterface(SecretItem("alice", "secret")), """{"item":{"owner":"alice"}}""")
    }

    @Test
    fun `a value a serializer writes as another kind than its schema admits is left out`() {
        val ownerOnly = objectOf("owner" to STRING)
        assertMasked(ownerOnly, CustomPropSerializerBean("alice"), "{}")
        assertMasked(objectOf("bean" to STRING), HoldsInlineBean(InlineBean(Nested("n", 1))), "{}")
        assertMasked(objectOf("payload" to STRING), HoldsRawValue("""{"leak":1}"""), "{}")
        // An array keeps its count: the element is null in its place.
        val tags = objectOf("tags" to arrayOfItems(STRING))
        assertMasked(tags, CustomArrayElementBean(arrayOf("ab")), """{"tags":[null]}""")
        // The payload's own root is null.
        assertMasked(ownerOnly, WithJsonValue("alice"), "null")
        assertMasked(ownerOnly, CustomSerializedBean("alice"), "null")
    }

    @Test
    fun `a value a format writes as another kind than its schema admits is left out`() {
        assertMasked(objectOf("count" to INT), StringFormattedLong(7L), "{}")
        assertMasked(objectOf("status" to STRING), NumberFormattedEnumProp(Status.OPEN), "{}")
        assertMasked(objectOf("status" to STRING), HoldsNumericEnum(NumericEnum.FIRST), "{}")
        assertMasked(objectOf("at" to STRING), NumberFormattedInstant(Instant.ofEpochSecond(1L)), "{}")
        assertMasked(objectOf("dur" to STRING), NumberFormattedDuration(Duration.ofSeconds(1L)), "{}")
        // One element unwrapped, and a CharArray, which is written as a string.
        assertMasked(objectOf("tags" to arrayOfItems(STRING)), UnwrappedSingleStringArray(arrayOf("a")), "{}")
        assertMasked(objectOf("ints" to arrayOfItems(INT)), UnwrappedSingleIntArray(intArrayOf(1)), "{}")
        assertMasked(objectOf("chars" to arrayOfItems(STRING)), CharArrayHolder(charArrayOf('a', 'b')), "{}")
    }

    @Test
    fun `a value whose class says little of its JSON stays as it is when what was written fits`() {
        assertUnchanged(objectOf("items" to arrayOfItems(STRING)), HoldsList(listOf("a", "b")))
        assertUnchanged(
            objectOf("entries" to mapOf("type" to "object", "additionalProperties" to STRING)),
            HoldsMap(mapOf("k" to "v")),
        )
        assertUnchanged(objectOf("amount" to NUMBER), HoldsBigDecimal(BigDecimal("1.50")))
        assertUnchanged(objectOf("node" to OPEN_OBJECT), HoldsJsonNode(json("""{"any":[1,{"k":"v"}]}""")))
        assertUnchanged(objectOf("status" to STRING), HoldsBodyEnum(BodyEnum.A))
        assertUnchanged(objectOf("statuses" to arrayOfItems(STRING)), EnumArrayHolder(arrayOf(Status.OPEN)))
        assertUnchanged(objectOf("item" to STRING), HoldsAny("text"))
        assertMasked(objectOf("item" to STRING), HoldsAny(5), "{}")

        val chain = CyclicNode("a", CyclicNode("b", CyclicNode("c", null)))
        val open = objectOf("name" to STRING, "next" to objectOf("name" to STRING, "next" to OPEN_OBJECT))
        assertUnchanged(open, chain)
        val closed = objectOf("name" to STRING, "next" to objectOf("name" to STRING))
        assertMasked(closed, chain, """{"name":"a","next":{"name":"b"}}""")
    }

    @Test
    fun `an open object keeps what its values' schema admits, and an unconstrained value anything`() {
        val unconstrained = emptyMap<String, Any?>()
        assertUnchanged(objectOf("item" to unconstrained), HoldsAny(Nested("n", 1)))
        val arrays = objectOf("ints" to mapOf("type" to "array"), "tags" to mapOf("type" to "array"))
        assertUnchanged(arrays, PlainArrayHolder(intArrayOf(1), arrayOf("a")))

        val extra = OpenExtraHolder("k", 2)
        assertUnchanged(OPEN_OBJECT, extra)
        assertUnchanged(objectOf("known" to STRING) + ("additionalProperties" to INT), extra)
        assertMasked(objectOf("known" to STRING) + ("additionalProperties" to STRING), extra, """{"known":"k"}""")
    }

    @Test
    fun `a root, a property and an array element of another kind are left out where they stand`() {
        val event = PlainEvent(1L, "ok")
        assertMasked(arrayOfItems(STRING), event, "null")
        assertMasked(objectOf("amount" to STRING, "note" to STRING), event, """{"note":"ok"}""")

        val arrays = PlainArrayHolder(intArrayOf(1, 2), arrayOf("a"))
        assertMasked(
            objectOf("ints" to arrayOfItems(STRING), "tags" to arrayOfItems(STRING)),
            arrays,
            """{"ints":[null,null],"tags":["a"]}""",
        )
        assertMasked(objectOf("ints" to STRING, "tags" to arrayOfItems(STRING)), arrays, """{"tags":["a"]}""")
        assertMasked(
            objectOf("ints" to arrayOfItems(INT), "tags" to arrayOfItems(INT)),
            arrays,
            """{"ints":[1,2],"tags":[null]}""",
        )
    }

    @Test
    fun `a number admits the strings of a Double that is no finite number, and no other string`() {
        listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY).forEach { value ->
            assertUnchanged(objectOf("item" to NUMBER), HoldsAny(value))
        }
        assertMasked(objectOf("item" to NUMBER), HoldsAny("1.5"), "{}")
    }

    private companion object {
        const val PHONE = "13800000000"
        val STRING = mapOf("type" to "string")
        val INT = mapOf("type" to "integer")
        val NUMBER = mapOf("type" to "number")
        val BOOLEAN = mapOf("type" to "boolean")

        /** An object of no named property: open, whatever it holds. */
        val OPEN_OBJECT = mapOf("type" to "object")
        val NESTED = objectOf("label" to STRING, "qty" to INT)
        val NESTED_REF = mapOf("\$ref" to Manifest.schemaRef("Nested"))

        /** A closed object of [properties]. */
        fun objectOf(vararg properties: Pair<String, Map<String, Any?>>): Map<String, Any?> =
            mapOf("type" to "object", "properties" to mapOf(*properties))

        fun arrayOfItems(items: Map<String, Any?>): Map<String, Any?> = mapOf("type" to "array", "items" to items)
    }
}
