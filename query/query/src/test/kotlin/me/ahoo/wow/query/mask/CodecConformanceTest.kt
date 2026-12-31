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
import com.fasterxml.jackson.annotation.JsonFilter
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIdentityInfo
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonRawValue
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.annotation.JsonView
import com.fasterxml.jackson.annotation.ObjectIdGenerators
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
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonGenerator
import tools.jackson.core.json.JsonWriteFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonAppend
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.databind.cfg.EnumFeature
import tools.jackson.databind.json.JsonMapper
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
 * Security and conformance proof for [PayloadMasks.stateConforms] / [PayloadMasks.eventConforms] (#7827):
 * proves that live codec fast-path bypass is granted ONLY when Jackson's actual serializer graph for a strictly final
 * class is mathematically guaranteed to emit solely declared unmasked properties of admitted JSON kinds, and fails
 * closed on every sensitive, write-only, dynamic, non-final, value-class, custom-serialized, or mismatched shape.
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
    value class InlineText(val value: String)

    @JvmInline
    value class InlineBean(val nested: Nested)

    data class HoldsInline(val text: InlineText)

    data class HoldsInlineBean(val bean: InlineBean)

    data class HoldsUnwrapped(@field:JsonUnwrapped val nested: Nested)

    data class HoldsRawValue(@field:JsonRawValue val payload: String)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    data class PolymorphicRoot(val owner: String)

    data class HoldsPolymorphicProp(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
        val nested: Nested,
    )

    @JsonFilter("customFilter")
    data class FilteredBean(val owner: String)

    @JsonIdentityInfo(generator = ObjectIdGenerators.PropertyGenerator::class, property = "owner")
    data class IdentityBean(val owner: String)

    @JsonAppend(attrs = [JsonAppend.Attr(value = "extra")])
    data class AppendedBean(val owner: String)

    interface PublicView

    data class ViewedBean(@field:JsonView(PublicView::class) val owner: String)

    class CustomStringSerializer : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNumber(value.length)
        }
    }

    class CustomNullSerializer : ValueSerializer<Any?>() {
        override fun serialize(value: Any?, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("null")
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

    data class CustomNullPropBean(
        @field:JsonSerialize(nullsUsing = CustomNullSerializer::class)
        val owner: String?,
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

    open class OpenClass(val owner: String)

    data class HoldsInterface(val item: SomeInterface)

    data class HoldsOpen(val item: OpenClass)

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
        eventName: String = "PlainEvent",
        eventSchema: Map<String, Any?> = mapOf(
            "type" to "object",
            "properties" to mapOf("amount" to INT, "note" to STRING),
        ),
        extraDefs: Map<String, Map<String, Any?>> = emptyMap(),
    ): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                type.context,
                aggregates = listOf(
                    AggregateManifest(
                        type.name,
                        state = StateManifest(Manifest.schemaRef("State")),
                        events = listOf(EventManifest(eventName, schema = Manifest.schemaRef("Event"))),
                    ),
                ),
            ),
        ),
        defs = mapOf("State" to stateSchema, "Event" to eventSchema) + extraDefs,
    )

    private fun fullClosedStateSchema(): Map<String, Any?> = mapOf(
        "type" to "object",
        "properties" to mapOf(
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
            "ints" to mapOf("type" to "array", "items" to INT),
            "longs" to mapOf("type" to "array", "items" to INT),
            "shorts" to mapOf("type" to "array", "items" to INT),
            "floats" to mapOf("type" to "array", "items" to NUMBER),
            "doubles" to mapOf("type" to "array", "items" to NUMBER),
            "flags" to mapOf("type" to "array", "items" to BOOLEAN),
            "tags" to mapOf("type" to "array", "items" to STRING),
            "items" to mapOf("type" to "array", "items" to mapOf("\$ref" to Manifest.schemaRef("Nested"))),
            "nested" to mapOf("\$ref" to Manifest.schemaRef("Nested")),
        ),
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
    fun `closed unmasked final state and event with all supported scalar, time, enum, array, and nested types conform`() {
        val nestedSchema = mapOf(
            "type" to "object",
            "properties" to mapOf("label" to STRING, "qty" to INT),
        )
        val masks = PayloadMasks(manifestOf(fullClosedStateSchema(), extraDefs = mapOf("Nested" to nestedSchema)))
        masks.stateConforms(type, revealsDisplay = false, FullClosedState::class.java, StateJson.mapper)
            .assert().isTrue()
        masks.eventConforms(
            type,
            "shop.order.PlainEvent",
            revealsDisplay = false,
            PlainEvent::class.java,
            StateJson.mapper
        )
            .assert().isTrue()

        // Cross-check: serialized live sample actually produces null (unchanged) through stateMaskOf and eventMaskOf.
        val stateJson = StateJson.mapper.readTree(StateJson.mapper.writeValueAsString(fullClosedStateSample()))
        checkNotNull(masks.stateMaskOf(type, revealsDisplay = false)).invoke(stateJson).assert().isNull()
        val eventJson = StateJson.mapper.readTree(StateJson.mapper.writeValueAsString(PlainEvent(99L, "ok")))
        checkNotNull(masks.eventMaskOf(type, "shop.order.PlainEvent", revealsDisplay = false)).invoke(eventJson)
            .assert().isNull()
    }

    @Test
    fun `empty schema, missing aggregate, framework events, NONE masks, and revealed DISPLAY conform`() {
        val displaySchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "owner" to STRING,
                "phone" to mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "display")),
            ),
        )
        val masks = PayloadMasks(manifestOf(displaySchema, eventSchema = displaySchema))
        // DISPLAY is masked when revealsDisplay=false, unmasked and conforming when revealsDisplay=true.
        masks.stateConforms(type, revealsDisplay = false, SensitiveState::class.java, StateJson.mapper)
            .assert().isFalse()
        masks.stateConforms(type, revealsDisplay = true, SensitiveState::class.java, StateJson.mapper)
            .assert().isTrue()
        masks.eventConforms(type, "PlainEvent", revealsDisplay = false, SensitiveState::class.java, StateJson.mapper)
            .assert().isFalse()
        masks.eventConforms(type, "PlainEvent", revealsDisplay = true, SensitiveState::class.java, StateJson.mapper)
            .assert().isTrue()

        // Missing aggregate, empty schema (masker == null), framework event, unknown event with masksUnknown=false.
        masks.stateConforms(AggregateType("shop", "other"), false, PlainEvent::class.java, StateJson.mapper)
            .assert().isTrue()
        masks.eventConforms(type, Lifecycle.OWNER_TRANSFERRED, false, PlainEvent::class.java, StateJson.mapper)
            .assert().isTrue()
        PayloadMasks.NONE.eventConforms(type, "Unknown", false, PlainEvent::class.java, StateJson.mapper)
            .assert().isTrue()
        val emptySchemaMasks = PayloadMasks(manifestOf(emptyMap(), eventSchema = emptyMap()))
        emptySchemaMasks.stateConforms(type, false, HoldsAny::class.java, StateJson.mapper).assert().isTrue()
        emptySchemaMasks.eventConforms(type, "PlainEvent", false, HoldsAny::class.java, StateJson.mapper)
            .assert().isTrue()

        // Unknown event with masksUnknown=true and ScheduleSet NEVER conform.
        masks.eventConforms(type, "Unknown", false, PlainEvent::class.java, StateJson.mapper).assert().isFalse()
        masks.eventConforms(type, Schedules.SCHEDULE_SET, false, PlainEvent::class.java, StateJson.mapper)
            .assert().isFalse()
    }

    @Test
    fun `open object, unconstrained property, and unconstrained array items conform while mismatched open values reject`() {
        // Property with empty schema ({}) has !shape.walks, so even Any property conforms.
        val freePropSchema = mapOf("type" to "object", "properties" to mapOf("item" to emptyMap<String, Any?>()))
        PayloadMasks(manifestOf(freePropSchema))
            .stateConforms(type, false, HoldsAny::class.java, StateJson.mapper).assert().isTrue()

        // Unconstrained array items ({}) conforms for both primitive and object arrays.
        val openArrays = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "ints" to mapOf("type" to "array"),
                "tags" to mapOf("type" to "array"),
            ),
        )
        PayloadMasks(manifestOf(openArrays))
            .stateConforms(type, false, PlainArrayHolder::class.java, StateJson.mapper).assert().isTrue()

        // Open object with additionalProperties=integer: declared "known" is string, undeclared "extra" is Int -> conforms.
        val openTypedGood = mapOf(
            "type" to "object",
            "properties" to mapOf("known" to STRING),
            "additionalProperties" to INT,
        )
        PayloadMasks(manifestOf(openTypedGood))
            .stateConforms(type, false, OpenExtraHolder::class.java, StateJson.mapper).assert().isTrue()

        // Open object with additionalProperties=string: undeclared "extra" is Int -> fails closed!
        val openTypedBad = mapOf(
            "type" to "object",
            "properties" to mapOf("known" to STRING),
            "additionalProperties" to STRING,
        )
        PayloadMasks(manifestOf(openTypedBad))
            .stateConforms(type, false, OpenExtraHolder::class.java, StateJson.mapper).assert().isFalse()

        // Plain open object (type: object, no properties, no additionalProperties): any final bean conforms.
        val plainObject = mapOf("type" to "object")
        PayloadMasks(manifestOf(plainObject))
            .stateConforms(type, false, OpenExtraHolder::class.java, StateJson.mapper).assert().isTrue()
    }

    @Test
    fun `sensitive CONFIDENTIAL and writeOnly schemas never conform`() {
        val confidential = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "owner" to STRING,
                "phone" to mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential")),
            ),
        )
        PayloadMasks(manifestOf(confidential))
            .stateConforms(type, revealsDisplay = true, SensitiveState::class.java, StateJson.mapper)
            .assert().isFalse()

        val writeOnly = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "owner" to STRING,
                "phone" to mapOf("type" to "string", "writeOnly" to true),
            ),
        )
        PayloadMasks(manifestOf(writeOnly))
            .stateConforms(type, revealsDisplay = false, SensitiveState::class.java, StateJson.mapper)
            .assert().isFalse()
    }

    @Test
    fun `undeclared getters, renames, Jackson structural annotations, value classes, and custom serializers fail closed`() {
        val ownerOnly = mapOf("type" to "object", "properties" to mapOf("owner" to STRING))
        val masks = PayloadMasks(manifestOf(ownerOnly))

        listOf(
            WithExtraGetter::class.java,
            RenamedProperty::class.java,
            WithAnyGetter::class.java,
            WithJsonValue::class.java,
            PolymorphicRoot::class.java,
            FilteredBean::class.java,
            IdentityBean::class.java,
            AppendedBean::class.java,
            ViewedBean::class.java,
            CustomSerializedBean::class.java,
            CustomPropSerializerBean::class.java,
            CustomNullPropBean::class.java,
        ).forEach { clazz ->
            masks.stateConforms(type, false, clazz, StateJson.mapper)
                .assert().describedAs(clazz.simpleName).isFalse()
        }

        // Value classes (over String and over Bean), @JsonUnwrapped, @JsonRawValue, property-level @JsonTypeInfo.
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("text" to STRING))))
            .stateConforms(type, false, HoldsInline::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("bean" to mapOf("type" to "object")))))
            .stateConforms(type, false, HoldsInlineBean::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(
            manifestOf(mapOf("type" to "object", "properties" to mapOf("label" to STRING, "qty" to INT))),
        ).stateConforms(type, false, HoldsUnwrapped::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("payload" to STRING))))
            .stateConforms(type, false, HoldsRawValue::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(
            manifestOf(
                mapOf(
                    "type" to "object",
                    "properties" to mapOf("nested" to mapOf("type" to "object", "properties" to mapOf("label" to STRING, "qty" to INT))),
                ),
            ),
        ).stateConforms(type, false, HoldsPolymorphicProp::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(
            manifestOf(
                mapOf("type" to "object", "properties" to mapOf("tags" to mapOf("type" to "array", "items" to STRING)))
            ),
        ).stateConforms(type, false, CustomArrayElementBean::class.java, StateJson.mapper).assert().isFalse()
    }

    @Test
    fun `non-final types, containers, BigDecimal, JsonNode, body enums, and recursive beans fail closed`() {
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("owner" to STRING))))
            .stateConforms(type, false, SomeInterface::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("owner" to STRING))))
            .stateConforms(type, false, OpenClass::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("item" to mapOf("type" to "object")))))
            .stateConforms(type, false, HoldsInterface::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("item" to mapOf("type" to "object")))))
            .stateConforms(type, false, HoldsOpen::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("item" to STRING))))
            .stateConforms(type, false, HoldsAny::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(
            manifestOf(
                mapOf("type" to "object", "properties" to mapOf("items" to mapOf("type" to "array", "items" to STRING)))
            ),
        ).stateConforms(type, false, HoldsList::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(
            manifestOf(
                mapOf(
                    "type" to "object",
                    "properties" to mapOf("entries" to mapOf("type" to "object", "additionalProperties" to STRING))
                )
            ),
        ).stateConforms(type, false, HoldsMap::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("amount" to NUMBER))))
            .stateConforms(type, false, HoldsBigDecimal::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("node" to mapOf("type" to "object")))))
            .stateConforms(type, false, HoldsJsonNode::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("status" to STRING))))
            .stateConforms(type, false, HoldsBodyEnum::class.java, StateJson.mapper).assert().isFalse()

        // Recursive/cyclic final bean fails closed.
        val cyclicSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "name" to STRING,
                "next" to mapOf("type" to "object", "properties" to mapOf("name" to STRING, "next" to mapOf("type" to "object"))),
            ),
        )
        PayloadMasks(manifestOf(cyclicSchema))
            .stateConforms(type, false, CyclicNode::class.java, StateJson.mapper).assert().isFalse()
    }

    @Test
    fun `format overrides, mapper feature flags, custom null serializer, and kind mismatches fail closed`() {
        // @JsonFormat overrides on properties and classes.
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("count" to INT))))
            .stateConforms(type, false, StringFormattedLong::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("status" to STRING))))
            .stateConforms(type, false, NumberFormattedEnumProp::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("status" to STRING))))
            .stateConforms(type, false, HoldsNumericEnum::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("at" to STRING))))
            .stateConforms(type, false, NumberFormattedInstant::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("dur" to STRING))))
            .stateConforms(type, false, NumberFormattedDuration::class.java, StateJson.mapper).assert().isFalse()

        // Mapper-level feature toggles.
        val numbersAsStrings: JsonMapper = WowJson.builder()
            .enable(JsonWriteFeature.WRITE_NUMBERS_AS_STRINGS).build()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("amount" to INT, "note" to STRING))))
            .stateConforms(type, false, PlainEvent::class.java, numbersAsStrings).assert().isFalse()

        data class FloatHolder(val value: Double)
        val noNanStrings: JsonMapper = WowJson.builder()
            .disable(JsonWriteFeature.WRITE_NAN_AS_STRINGS).build()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("value" to NUMBER))))
            .stateConforms(type, false, FloatHolder::class.java, noNanStrings).assert().isFalse()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("value" to NUMBER))))
            .stateConforms(type, false, FloatHolder::class.java, numbersAsStrings).assert().isFalse()

        data class EnumHolder(val status: Status)
        val enumsAsIndex: JsonMapper = WowJson.builder()
            .enable(EnumFeature.WRITE_ENUMS_USING_INDEX).build()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("status" to STRING))))
            .stateConforms(type, false, EnumHolder::class.java, enumsAsIndex).assert().isFalse()

        data class TimeHolder(val at: Instant)
        val datesAsTimestamps: JsonMapper = WowJson.builder()
            .enable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS).build()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("at" to STRING))))
            .stateConforms(type, false, TimeHolder::class.java, datesAsTimestamps).assert().isFalse()

        data class DurationHolder(val dur: Duration)
        val durationsAsTimestamps: JsonMapper = WowJson.builder()
            .enable(DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS).build()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("dur" to STRING))))
            .stateConforms(type, false, DurationHolder::class.java, durationsAsTimestamps).assert().isFalse()
    }

    @Test
    fun `config format overrides, enum arrays, and CharArray serialization edge cases are enforced`() {
        data class EnumHolder(val status: Status)
        val enumOverrideMapper: JsonMapper = WowJson.builder()
            .withConfigOverride(Status::class.java) {
                it.setFormat(JsonFormat.Value.forShape(JsonFormat.Shape.NUMBER))
            }
            .build()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("status" to STRING))))
            .stateConforms(type, false, EnumHolder::class.java, enumOverrideMapper).assert().isFalse()

        val enumArraySchema = mapOf(
            "type" to "object",
            "properties" to mapOf("statuses" to mapOf("type" to "array", "items" to STRING)),
        )
        PayloadMasks(manifestOf(enumArraySchema))
            .stateConforms(type, false, EnumArrayHolder::class.java, StateJson.mapper).assert().isTrue()
        PayloadMasks(manifestOf(enumArraySchema))
            .stateConforms(type, false, EnumArrayHolder::class.java, enumOverrideMapper).assert().isFalse()

        // CharArray serializes as a JSON string by default, NOT an array: must fail closed against array schema.
        val charArraySchema = mapOf(
            "type" to "object",
            "properties" to mapOf("chars" to mapOf("type" to "array", "items" to STRING)),
        )
        PayloadMasks(manifestOf(charArraySchema))
            .stateConforms(type, false, CharArrayHolder::class.java, StateJson.mapper).assert().isFalse()
    }

    @Test
    fun `single-element array unwrapping, array content JsonTypeInfo, and WRAP_ROOT_VALUE fail closed`() {
        val tagsSchema = mapOf(
            "type" to "object",
            "properties" to mapOf("tags" to mapOf("type" to "array", "items" to STRING)),
        )
        val intsSchema = mapOf(
            "type" to "object",
            "properties" to mapOf("ints" to mapOf("type" to "array", "items" to INT)),
        )
        // Property-level @JsonFormat(WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED) on String[] and IntArray.
        PayloadMasks(manifestOf(tagsSchema))
            .stateConforms(type, false, UnwrappedSingleStringArray::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(manifestOf(intsSchema))
            .stateConforms(type, false, UnwrappedSingleIntArray::class.java, StateJson.mapper).assert().isFalse()

        // Mapper-level SerializationFeature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED and configOverride.
        val unwrapMapper = WowJson.builder()
            .enable(SerializationFeature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED).build()
        val arraySchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "ints" to mapOf("type" to "array", "items" to INT),
                "tags" to mapOf("type" to "array", "items" to STRING),
            ),
        )
        PayloadMasks(manifestOf(arraySchema))
            .stateConforms(type, false, PlainArrayHolder::class.java, unwrapMapper).assert().isFalse()
        val unwrapOverrideMapper = WowJson.builder()
            .withConfigOverride(Array<String>::class.java) {
                it.setFormat(
                    JsonFormat.Value.empty().withFeature(JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED),
                )
            }
            .build()
        PayloadMasks(manifestOf(arraySchema))
            .stateConforms(type, false, PlainArrayHolder::class.java, unwrapOverrideMapper).assert().isFalse()

        // Property-level @JsonTypeInfo on array elements attaches content TypeSerializer emitting undeclared "@type".
        val nestedSchema = mapOf("type" to "object", "properties" to mapOf("label" to STRING, "qty" to INT))
        val polyArraySchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "items" to mapOf("type" to "array", "items" to mapOf("\$ref" to Manifest.schemaRef("Nested"))),
            ),
        )
        PayloadMasks(manifestOf(polyArraySchema, extraDefs = mapOf("Nested" to nestedSchema)))
            .stateConforms(type, false, PolymorphicArrayElements::class.java, StateJson.mapper).assert().isFalse()

        // Mapper-level SerializationFeature.WRAP_ROOT_VALUE wraps root object under class name.
        val wrapRootMapper = WowJson.builder().enable(SerializationFeature.WRAP_ROOT_VALUE).build()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("amount" to INT, "note" to STRING))))
            .stateConforms(type, false, PlainEvent::class.java, wrapRootMapper).assert().isFalse()
    }

    @Test
    fun `root, property, and array element kind mismatches fail closed`() {
        PayloadMasks(manifestOf(mapOf("type" to "array", "items" to STRING)))
            .stateConforms(type, false, PlainEvent::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(manifestOf(mapOf("type" to "object", "properties" to mapOf("amount" to STRING, "note" to STRING))))
            .stateConforms(type, false, PlainEvent::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(
            manifestOf(
                mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "ints" to mapOf("type" to "array", "items" to STRING),
                        "tags" to mapOf("type" to "array", "items" to STRING),
                    ),
                ),
            ),
        ).stateConforms(type, false, PlainArrayHolder::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(
            manifestOf(
                mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "ints" to STRING,
                        "tags" to mapOf("type" to "array", "items" to STRING),
                    ),
                ),
            ),
        ).stateConforms(type, false, PlainArrayHolder::class.java, StateJson.mapper).assert().isFalse()
        PayloadMasks(
            manifestOf(
                mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "ints" to mapOf("type" to "array", "items" to INT),
                        "tags" to mapOf("type" to "array", "items" to INT),
                    ),
                ),
            ),
        ).stateConforms(type, false, PlainArrayHolder::class.java, StateJson.mapper).assert().isFalse()
    }

    private companion object {
        val STRING = mapOf("type" to "string")
        val INT = mapOf("type" to "integer")
        val NUMBER = mapOf("type" to "number")
        val BOOLEAN = mapOf("type" to "boolean")
    }
}
