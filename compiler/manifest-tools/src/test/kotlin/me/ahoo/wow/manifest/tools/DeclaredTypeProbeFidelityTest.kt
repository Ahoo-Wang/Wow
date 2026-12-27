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
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.eventFragment
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.KeyDeserializer
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.Calendar
import java.util.Date
import java.util.Optional
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fidelity and property-reader regression tests for #10389: property-level `as`/`contentAs`/`keyUsing`/`anySetter`
 * readers, JSON-subtree fidelity fallback and non-deterministic writer warnings, body-var mutation and nullable
 * `@JsonTypeInfo`, untrusted `InvalidFormatException`/`reportInputMismatch`/`null`-return warnings,
 * `@JsonValue`/`ToStringSerializer` member loss, Java `record` sampling, and Kotlin `lateinit var` rebuilding.
 */
class DeclaredTypeProbeFidelityTest {
    private val stringSchema = """{"type":"string"}"""
    private val objectSchema = """{"type":"object"}"""

    interface Contact {
        val label: String
    }

    data class PhoneContact(override val label: String) : Contact

    open class ContactHolder(
        @get:JsonDeserialize(`as` = PhoneContact::class)
        open val contact: Contact,
    )

    class InheritedContactAsState(val id: String, contact: Contact) : ContactHolder(contact)

    class PropertyAsState(
        val id: String,
        @param:JsonDeserialize(`as` = PhoneContact::class)
        val contact: Contact,
    )

    class ContentAsState(
        val id: String,
        @param:JsonDeserialize(contentAs = PhoneContact::class)
        val contacts: List<Contact>,
        @param:JsonDeserialize(contentAs = PhoneContact::class)
        val primary: Optional<Contact>,
    )

    class TimeZoneKeyWriter : ValueSerializer<TimeZone>() {
        override fun serialize(value: TimeZone, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeName(value.id)
        }
    }

    class TimeZoneKeyReader : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = TimeZone.getTimeZone(key)
    }

    class CustomKeyMapState(
        val id: String,
        @get:JsonSerialize(keyUsing = TimeZoneKeyWriter::class)
        @param:JsonDeserialize(keyUsing = TimeZoneKeyReader::class)
        val offsets: LinkedHashMap<TimeZone, String>,
    )

    abstract class AbstractStringMap : AbstractMap<String, String>()

    class AbstractMapState(val id: String, val entries: AbstractStringMap)

    sealed interface AnyEntry {
        val code: String
    }

    data class ConcreteAnyEntry(override val code: String) : AnyEntry

    class AnyEntryReader : ValueDeserializer<AnyEntry>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): AnyEntry =
            ConcreteAnyEntry(ctxt.readTree(p).path("code").asString(""))
    }

    class AnySetterReadWholeState(val id: String = "i") {
        private val extra = linkedMapOf<String, AnyEntry>()

        @JsonAnyGetter
        fun extra(): Map<String, AnyEntry> = extra

        @JsonAnySetter
        @JsonDeserialize(contentUsing = AnyEntryReader::class)
        fun put(name: String, value: AnyEntry) {
            extra[name] = value
        }
    }

    class TwoScaleWriter : ValueSerializer<BigDecimal>() {
        override fun serialize(value: BigDecimal, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.setScale(2, RoundingMode.HALF_UP).toPlainString())
        }
    }

    class TwoScaleReader : ValueDeserializer<BigDecimal>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): BigDecimal = BigDecimal(p.string)
    }

    class ScaledAmountState(
        val id: String,
        @get:JsonSerialize(using = TwoScaleWriter::class)
        @param:JsonDeserialize(using = TwoScaleReader::class)
        val amount: BigDecimal,
    )

    class OpaqueTag(private val raw: String) {
        fun wire(): String = raw
    }

    class OpaqueTagWriter : ValueSerializer<OpaqueTag>() {
        override fun serialize(value: OpaqueTag, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.wire())
        }
    }

    class OpaqueTagReader : ValueDeserializer<OpaqueTag>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): OpaqueTag = OpaqueTag(p.string)
    }

    class OpaquePropertyState(
        val id: String,
        @get:JsonSerialize(using = OpaqueTagWriter::class)
        @param:JsonDeserialize(using = OpaqueTagReader::class)
        val tag: OpaqueTag,
    )

    class NonDetWriter : ValueSerializer<NonDetValue>() {
        override fun serialize(value: NonDetValue, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("${value.raw}-${COUNTER.incrementAndGet()}")
        }
    }

    class NonDetReader : ValueDeserializer<NonDetValue>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NonDetValue =
            NonDetValue(p.string.substringBeforeLast('-'))
    }

    @JsonSerialize(using = NonDetWriter::class)
    @JsonDeserialize(using = NonDetReader::class)
    class NonDetValue(val raw: String)

    class NonDetOpaqueWriter : ValueSerializer<OpaqueTag>() {
        override fun serialize(value: OpaqueTag, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("${value.wire()}-${COUNTER.incrementAndGet()}")
        }
    }

    class NonDetOpaqueReader : ValueDeserializer<OpaqueTag>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): OpaqueTag = OpaqueTag(p.string)
    }

    class NonDetState(val id: String, val token: NonDetValue)

    class NonDetPropertyState(
        val id: String,
        @get:JsonSerialize(using = NonDetOpaqueWriter::class)
        @param:JsonDeserialize(using = NonDetOpaqueReader::class)
        val stamp: OpaqueTag,
    )

    class BodyVarBrokenHexState(val id: String = "i") {
        @get:JsonFormat(shape = JsonFormat.Shape.STRING, radix = 16)
        @set:JsonDeserialize(using = DeclaredTypeProbeEdgesTest.WrongDecimalReader::class)
        var value: Long = 0
    }

    interface PropBrokenShape

    class BrokenShapeReader : ValueDeserializer<PropBrokenLeaf>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PropBrokenLeaf {
            error("broken subtype reader")
        }
    }

    @JsonDeserialize(using = BrokenShapeReader::class)
    data class PropBrokenLeaf(val raw: String) : PropBrokenShape

    class NullableBodyPropTypedState(val id: String = "i") {
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @field:JsonSubTypes(JsonSubTypes.Type(PropBrokenLeaf::class, name = "leaf"))
        var shape: PropBrokenShape? = null
    }

    class WeirdStringReader : ValueDeserializer<PrivateWeirdString>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PrivateWeirdString {
            val raw = p.string
            if (!raw.startsWith("OK-")) {
                throw ctxt.weirdStringException(raw, PrivateWeirdString::class.java, "must start with OK-")
            }
            return PrivateWeirdString.of(raw)
        }
    }

    @JsonDeserialize(using = WeirdStringReader::class)
    class PrivateWeirdString private constructor(private val raw: String) {
        @JsonValue
        fun wire(): String = raw

        companion object {
            fun of(raw: String): PrivateWeirdString = PrivateWeirdString(raw)
        }
    }

    class MismatchReportReader : ValueDeserializer<PrivateMismatchReport>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PrivateMismatchReport {
            val raw = p.string
            if (!raw.startsWith("OK-")) {
                ctxt.reportInputMismatch<PrivateMismatchReport>(
                    PrivateMismatchReport::class.java,
                    "expected OK- prefix",
                )
            }
            return PrivateMismatchReport.of(raw)
        }
    }

    @JsonDeserialize(using = MismatchReportReader::class)
    class PrivateMismatchReport private constructor(private val raw: String) {
        @JsonValue
        fun wire(): String = raw

        companion object {
            fun of(raw: String): PrivateMismatchReport = PrivateMismatchReport(raw)
        }
    }

    class PrivateNullableReader : ValueDeserializer<PrivateNullable>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PrivateNullable? {
            val raw = p.string
            return if (raw.startsWith("OK-")) PrivateNullable.of(raw) else null
        }
    }

    @JsonDeserialize(using = PrivateNullableReader::class)
    class PrivateNullable private constructor(private val raw: String) {
        @JsonValue
        fun wire(): String = raw

        companion object {
            fun of(raw: String): PrivateNullable = PrivateNullable(raw)
        }
    }

    class UntrustedReadersState(
        val id: String,
        val weird: PrivateWeirdString,
        val mismatch: PrivateMismatchReport,
        val nullable: PrivateNullable,
    )

    data class LossyMoney(val currency: String, val cents: Long) {
        @JsonValue
        fun wire(): Long = cents

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(cents: Long): LossyMoney = LossyMoney("USD", cents)
        }
    }

    class LossyMoneyEvent(val id: String, val money: LossyMoney)

    class LossyJsonValueVar(val label: String) {
        var seen: Int = 0

        @JsonValue
        fun wire(): String = label

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(label: String): LossyJsonValueVar = LossyJsonValueVar(label)
        }
    }

    class LossyJsonValueVarState(val id: String, val tag: LossyJsonValueVar)

    @JsonSerialize(using = ToStringSerializer::class)
    class LossyToString(val code: String) {
        var seen: Int = 0

        override fun toString(): String = code

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(code: String): LossyToString = LossyToString(code)
        }
    }

    class LossyToStringState(val id: String, val tag: LossyToString)

    class JavaRecordBadState(val id: String, val rec: JavaDeclaredRecord)

    class JavaRecordGoodState(val id: String, val rec: JavaDeclaredRecord.Readable)

    class JavaRecordLossyMoneyState(val id: String, val money: JavaDeclaredRecord.LossyMoney)

    class MinutesDurationWriter : ValueSerializer<Duration>() {
        override fun serialize(value: Duration, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNumber(value.toMinutes())
        }
    }

    class MinutesDurationReader : ValueDeserializer<Duration>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Duration =
            Duration.ofMinutes(p.longValue)
    }

    class DateDayReader : ValueDeserializer<Date>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Date =
            SimpleDateFormat("yyyy-MM-dd").apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(p.string)
    }

    class CalendarDayWriter : ValueSerializer<Calendar>() {
        override fun serialize(value: Calendar, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(
                SimpleDateFormat("yyyy-MM-dd").apply { timeZone = TimeZone.getTimeZone("UTC") }.format(value.time),
            )
        }
    }

    class CalendarDayReader : ValueDeserializer<Calendar>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Calendar =
            Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                time = SimpleDateFormat("yyyy-MM-dd").apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(p.string)
            }
    }

    class CoarseTimeFormatsState(
        val id: String,
        @field:JsonFormat(pattern = "HH:mm")
        val opensAt: LocalTime,
        @field:JsonFormat(pattern = "yyyy-MM-dd", timezone = "UTC")
        @param:JsonDeserialize(using = DateDayReader::class)
        val bookedOn: Date,
        @field:JsonFormat(pattern = "uuuu/MM/dd")
        val localDay: LocalDate,
        @field:JsonFormat(pattern = "uuuu-MM-dd HH:mm", timezone = "UTC")
        val happenedAt: Instant,
        @get:JsonSerialize(using = MinutesDurationWriter::class)
        @param:JsonDeserialize(using = MinutesDurationReader::class)
        val timeout: Duration,
        @get:JsonSerialize(using = CalendarDayWriter::class)
        @param:JsonDeserialize(using = CalendarDayReader::class)
        val calDay: Calendar,
    )

    class ConstTimeWriter : ValueSerializer<LocalTime>() {
        override fun serialize(value: LocalTime, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("00:00")
        }
    }

    class ConstTimeReader : ValueDeserializer<LocalTime>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): LocalTime = LocalTime.parse(p.string)
    }

    class ConstTimeState(
        val id: String,
        @get:JsonSerialize(using = ConstTimeWriter::class)
        @param:JsonDeserialize(using = ConstTimeReader::class)
        val opensAt: LocalTime,
    )

    class PlainParamOpaque(raw: String) {
        private val stored = raw
        fun wire(): String = stored
    }

    class PlainParamOpaqueWriter : ValueSerializer<PlainParamOpaque>() {
        override fun serialize(value: PlainParamOpaque, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.wire())
        }
    }

    class PlainParamOpaqueReader : ValueDeserializer<PlainParamOpaque>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PlainParamOpaque =
            PlainParamOpaque(p.string)
    }

    class PlainParamOpaquePropertyState(
        val id: String,
        @get:JsonSerialize(using = PlainParamOpaqueWriter::class)
        @param:JsonDeserialize(using = PlainParamOpaqueReader::class)
        val tag: PlainParamOpaque,
    )

    class PlainParamConstWriter : ValueSerializer<PlainParamOpaque>() {
        override fun serialize(value: PlainParamOpaque, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("CONST")
        }
    }

    class PlainParamConstPropertyState(
        val id: String,
        @get:JsonSerialize(using = PlainParamConstWriter::class)
        @param:JsonDeserialize(using = PlainParamOpaqueReader::class)
        val tag: PlainParamOpaque,
    )

    class IgnoredParamHolder(@Suppress("UNUSED_PARAMETER") raw: String) {
        val raw: String = "fixed"
        private val token: Int = COUNTER.incrementAndGet()
        override fun equals(other: Any?): Boolean = other is IgnoredParamHolder && other.token == token
        override fun hashCode(): Int = token
    }

    class IgnoredParamWriter : ValueSerializer<IgnoredParamHolder>() {
        override fun serialize(value: IgnoredParamHolder, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.raw)
        }
    }

    class IgnoredParamReader : ValueDeserializer<IgnoredParamHolder>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): IgnoredParamHolder =
            IgnoredParamHolder(p.string)
    }

    class IgnoredParamPropertyState(
        val id: String,
        @get:JsonSerialize(using = IgnoredParamWriter::class)
        @param:JsonDeserialize(using = IgnoredParamReader::class)
        val held: IgnoredParamHolder,
    )

    class NestedPlainParamValue(val inner: PlainParamOpaque) {
        @JsonValue
        fun wire(): String = inner.wire()

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): NestedPlainParamValue = NestedPlainParamValue(PlainParamOpaque(raw))
        }
    }

    class NestedPlainParamState(val id: String, val nested: NestedPlainParamValue)

    class LateinitOwnerState(
        val id: String,
        @get:JsonSerialize(using = OpaqueTagWriter::class)
        @param:JsonDeserialize(using = OpaqueTagReader::class)
        val tag: OpaqueTag? = null,
    ) {
        lateinit var extra: String
    }

    class Iban private constructor(val text: String, val country: String) {
        @JsonValue
        fun wire(): String = text

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun parse(text: String): Iban = Iban(text, text.take(2))
        }
    }

    data class ProductCode(val brand: String, val sku: String) {
        @JsonValue
        fun wire(): String = "$brand-$sku"

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun parse(text: String): ProductCode = text.split("-", limit = 2).let { ProductCode(it[0], it[1]) }
        }
    }

    class HyphenCodeWriter : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("PFX-$value")
        }
    }

    class HyphenCodeReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String {
            val parts = p.string.split("-")
            require(parts.size == 2 && parts[0] == "PFX") { "expected single hyphen" }
            return parts[1]
        }
    }

    class ValidValueObjectsState(
        val id: String = "i",
        val iban: Iban = Iban.parse("DE89"),
        val product: ProductCode = ProductCode("ACME", "42"),
        val protectedJava: JavaProtectedNull = JavaProtectedNull("ok"),
    ) {
        @get:JsonSerialize(using = HyphenCodeWriter::class)
        @set:JsonDeserialize(using = HyphenCodeReader::class)
        var tag: String = "init"
    }

    data class PlainMoney(val currency: String, val cents: Long)

    class CentsOnlyWriter : ValueSerializer<PlainMoney>() {
        override fun serialize(value: PlainMoney, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNumber(value.cents)
        }
    }

    class UsdOnlyReader : ValueDeserializer<PlainMoney>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PlainMoney =
            PlainMoney("USD", p.longValue)
    }

    class OrderLossyPriceState(
        val id: String,
        @get:JsonSerialize(using = CentsOnlyWriter::class)
        @param:JsonDeserialize(using = UsdOnlyReader::class)
        val price: PlainMoney,
    )

    class ConstStringReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String {
            p.string
            return "CONSTANT"
        }
    }

    data class UnwrappedInner(
        @get:JsonSerialize(using = HyphenCodeWriter::class)
        @param:JsonDeserialize(using = ConstStringReader::class)
        val code: String,
    )

    class UnwrappedConstPropertyState(
        val id: String,
        @field:JsonUnwrapped
        @param:JsonUnwrapped
        val inner: UnwrappedInner,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(JsonSubTypes.Type(WrapperConstState::class, name = "wrapped"))
    data class WrapperConstState(
        val id: String,
        @get:JsonSerialize(using = HyphenCodeWriter::class)
        @param:JsonDeserialize(using = ConstStringReader::class)
        val code: String,
    )

    class WrapperConstHolder(val id: String, val item: WrapperConstState)

    class ConstZeroWriter : ValueSerializer<BigDecimal>() {
        override fun serialize(value: BigDecimal, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("0.00")
        }
    }

    class ConstDecimalState(
        val id: String,
        @get:JsonSerialize(using = ConstZeroWriter::class)
        @param:JsonDeserialize(using = TwoScaleReader::class)
        val amount: BigDecimal,
    )

    class PrivateOpaque private constructor(private val raw: String) {
        fun wire(): String = raw

        companion object {
            fun of(raw: String): PrivateOpaque = PrivateOpaque(raw)
        }
    }

    class PrivateOpaqueWriter : ValueSerializer<PrivateOpaque>() {
        override fun serialize(value: PrivateOpaque, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.wire())
        }
    }

    class PrivateOpaqueReader : ValueDeserializer<PrivateOpaque>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PrivateOpaque =
            PrivateOpaque.of(p.string)
    }

    class PrivateOpaquePropertyState(
        val id: String,
        @get:JsonSerialize(using = PrivateOpaqueWriter::class)
        @param:JsonDeserialize(using = PrivateOpaqueReader::class)
        val tag: PrivateOpaque,
    )

    class MutableLossyPriceState(val id: String = "i") {
        @get:JsonSerialize(using = CentsOnlyWriter::class)
        @set:JsonDeserialize(using = UsdOnlyReader::class)
        var price: PlainMoney = PlainMoney("EUR", 10L)
    }

    class BodyVarDefaultProbeNumberState(val id: String = "i") {
        @get:JsonFormat(shape = JsonFormat.Shape.STRING, radix = 16)
        @set:JsonDeserialize(using = DeclaredTypeProbeEdgesTest.WrongDecimalReader::class)
        var value: Long = 23L
    }

    enum class TagLevel { LOW, HIGH }

    class LossyEnumVar(val code: String) {
        var level: TagLevel = TagLevel.LOW

        @JsonValue
        fun wire(): String = code

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(code: String): LossyEnumVar = LossyEnumVar(code)
        }
    }

    class LossyEnumVarState(val id: String, val tag: LossyEnumVar)

    sealed interface TagKind
    data class NamedTagKind(val label: String) : TagKind

    data class LossyAbstractMember(val kind: TagKind, val code: String) {
        @JsonValue
        fun wire(): String = code

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(code: String): LossyAbstractMember = LossyAbstractMember(NamedTagKind("fixed"), code)
        }
    }

    class LossyAbstractMemberState(val id: String, val tag: LossyAbstractMember)

    class PropMismatchReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String {
            val raw = p.string
            if (!raw.startsWith("OK-")) {
                ctxt.reportInputMismatch<String>(String::class.java, "expected OK- prefix")
            }
            return raw
        }
    }

    class PrivateOwnerPropMismatch private constructor(
        val id: String,
        @param:JsonDeserialize(using = PropMismatchReader::class)
        val tag: String,
    )

    class PrivateOwnerPropMismatchState(val id: String, val owner: PrivateOwnerPropMismatch)

    class ValidatedPublicToken(val code: String) {
        @JsonValue
        fun wire(): String = code

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(code: String): ValidatedPublicToken {
                require(code.endsWith("1")) { "must end with 1" }
                return ValidatedPublicToken(code)
            }
        }
    }

    object UnitMarker
    data class DeepLeaf(val v: String)
    data class DeepMid(val leaf: DeepLeaf)
    data class DeepTop(val mid: DeepMid)

    class UndecidedMembersValue(val code: String, val marker: UnitMarker, val deep: DeepTop) {
        var ignored: String
            get() = "fixed"
            set(_) = Unit

        @JsonValue
        fun wire(): String = code

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(code: String): UndecidedMembersValue =
                UndecidedMembersValue(code, UnitMarker, DeepTop(DeepMid(DeepLeaf(code))))
        }
    }

    class UndecidedMemberShapesState(
        val id: String,
        val validated: ValidatedPublicToken,
        val undecided: UndecidedMembersValue,
    )

    class ClockedOwnerBrokenPropState(
        val id: String,
        @get:JsonFormat(shape = JsonFormat.Shape.STRING, radix = 16)
        @param:JsonDeserialize(using = DeclaredTypeProbeEdgesTest.WrongDecimalReader::class)
        val value: Long,
    ) {
        val readAt: Instant get() = Instant.ofEpochMilli(COUNTER.incrementAndGet().toLong())
    }

    private fun responseFragment(type: Class<*>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                routes = listOf(
                    ServiceRouteManifest(
                        name = "show",
                        route = RouteManifest("GET", "/show"),
                        response = Manifest.refSchema(type.name),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun `property-level as, contentAs, keyUsing on LinkedHashMap, and anySetter contentUsing are accepted when readable`() {
        val warnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(Contact::class.java.name to objectSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(PropertyAsState::class.java)).defs.assert().isNotEmpty()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(Contact::class.java.name to objectSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(InheritedContactAsState::class.java)).defs.assert().isNotEmpty()
        warnings.assert().isEmpty()

        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(Contact::class.java.name to objectSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(ContentAsState::class.java)).defs.assert().isNotEmpty()
        warnings.assert().isEmpty()

        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(TimeZone::class.java.name to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(CustomKeyMapState::class.java)).defs.assert().isNotEmpty()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(TimeZone::class.java.name to stringSchema),
        ).complete(responseFragment(CustomKeyMapState::class.java)).defs.assert().isNotEmpty()
        // TimeZone is only a map key here (MapKeys does not consult schemaOverrides), so only the unused-key warning fires.
        warnings.single().assert().contains(TimeZone::class.java.name, "never applied in this module")
        warnings.clear()

        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(AnyEntry::class.java.name to objectSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(AnySetterReadWholeState::class.java)).defs.assert().isNotEmpty()
        warnings.assert().isEmpty()

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(AbstractStringMap::class.java.name to objectSchema),
            ).complete(stateFragment(AbstractMapState::class.java))
        }.message.assert().contains("has no reader for", AbstractStringMap::class.java.name)
    }

    @Test
    fun `scaled BigDecimal and opaque custom property pass via JSON subtree fallback, while non-deterministic writers warn`() {
        val warnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${ScaledAmountState::class.java.name}#amount" to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(ScaledAmountState::class.java)).defs.assert().isNotEmpty()
        warnings.assert().isEmpty()

        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${OpaquePropertyState::class.java.name}#tag" to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(OpaquePropertyState::class.java)).defs.assert().isNotEmpty()
        warnings.assert().isEmpty()

        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(NonDetValue::class.java.name to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(NonDetState::class.java))
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${NonDetPropertyState::class.java.name}#stamp" to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(NonDetPropertyState::class.java))
        warnings.assert().hasSize(2)
        warnings.any { it.contains(NonDetValue::class.java.name) && it.contains("non-deterministic") }.assert().isTrue()
        warnings.any { it.contains("${NonDetPropertyState::class.java.name}#stamp") && it.contains("non-deterministic") }
            .assert().isTrue()
    }

    @Test
    fun `body var with default 0 is mutated and refused, and nullable body var with property JsonTypeInfo is populated and refused`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${BodyVarBrokenHexState::class.java.name}#value" to stringSchema),
            ).complete(stateFragment(BodyVarBrokenHexState::class.java))
        }.message.assert().contains("read back a different value than it wrote")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${BodyVarDefaultProbeNumberState::class.java.name}#value" to stringSchema),
            ).complete(stateFragment(BodyVarDefaultProbeNumberState::class.java))
        }.message.assert().contains("read back a different value than it wrote")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(
                    PropBrokenShape::class.java.name to objectSchema,
                    PropBrokenLeaf::class.java.name to objectSchema,
                ),
            ).complete(stateFragment(NullableBodyPropTypedState::class.java))
        }.message.assert().contains("broken subtype reader")
    }

    @Test
    fun `private-constructor custom readers throwing InvalidFormatException, reportInputMismatch, or returning null warn instead of refusing`() {
        val warnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                PrivateWeirdString::class.java.name to stringSchema,
                PrivateMismatchReport::class.java.name to stringSchema,
                PrivateNullable::class.java.name to stringSchema,
            ),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(UntrustedReadersState::class.java))
        warnings.assert().hasSize(3)
        warnings.any { it.contains(PrivateWeirdString::class.java.name) }.assert().isTrue()
        warnings.any { it.contains(PrivateMismatchReport::class.java.name) }.assert().isTrue()
        warnings.any { it.contains(PrivateNullable::class.java.name) }.assert().isTrue()
    }

    @Test
    fun `declared JsonValue and non-platform ToStringSerializer classes losing val or var members are refused`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(LossyMoney::class.java.name to """{"type":"integer","format":"int64"}"""),
            ).complete(eventFragment(LossyMoneyEvent::class.java))
        }.message.assert().contains("does not preserve member currency")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(LossyJsonValueVar::class.java.name to stringSchema),
            ).complete(stateFragment(LossyJsonValueVarState::class.java))
        }.message.assert().contains("does not preserve mutable member seen")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(LossyToString::class.java.name to stringSchema),
            ).complete(stateFragment(LossyToStringState::class.java))
        }.message.assert().contains("does not preserve mutable member seen")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(LossyEnumVar::class.java.name to stringSchema),
            ).complete(stateFragment(LossyEnumVarState::class.java))
        }.message.assert().contains("does not preserve mutable member level")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(LossyAbstractMember::class.java.name to stringSchema),
            ).complete(stateFragment(LossyAbstractMemberState::class.java))
        }.message.assert().contains("does not preserve member kind")

        val propMismatchWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${PrivateOwnerPropMismatch::class.java.name}#tag" to stringSchema),
            WrittenModels(),
            propMismatchWarnings::add,
        ).complete(stateFragment(PrivateOwnerPropMismatchState::class.java))
        propMismatchWarnings.assert().hasSize(1)
        propMismatchWarnings.single().assert().contains("${PrivateOwnerPropMismatch::class.java.name}#tag")
    }

    @Test
    fun `public Java records are sampled via canonical constructor and lateinit var owners rebuild cleanly`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(JavaDeclaredRecord::class.java.name to stringSchema),
            ).complete(stateFragment(JavaRecordBadState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        val warnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(JavaDeclaredRecord.Readable::class.java.name to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(JavaRecordGoodState::class.java)).defs.assert().isNotEmpty()
        warnings.assert().isEmpty()

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(JavaDeclaredRecord.LossyMoney::class.java.name to """{"type":"integer","format":"int64"}"""),
            ).complete(stateFragment(JavaRecordLossyMoneyState::class.java))
        }.message.assert().contains("does not preserve member currency")

        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${LateinitOwnerState::class.java.name}#tag" to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(LateinitOwnerState::class.java)).defs.assert().isNotEmpty()
        warnings.assert().isEmpty()
    }

    @Test
    fun `private-ctor derived fields, hyphen-joined value objects, and public-ctor Java canonicalizing values build cleanly`() {
        val warnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                Iban::class.java.name to stringSchema,
                ProductCode::class.java.name to stringSchema,
                JavaProtectedNull::class.java.name to stringSchema,
                "${ValidValueObjectsState::class.java.name}#tag" to stringSchema,
            ),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(ValidValueObjectsState::class.java)).defs.assert().isNotEmpty()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                ValidatedPublicToken::class.java.name to stringSchema,
                UndecidedMembersValue::class.java.name to stringSchema,
            ),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(UndecidedMemberShapesState::class.java)).defs.assert().isNotEmpty()
        warnings.assert().isEmpty()
    }

    @Test
    fun `coarse time formats and plain-parameter opaque classes pass while constant time writers refuse and unconfirmed opaque writers warn`() {
        val warnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${CoarseTimeFormatsState::class.java.name}#opensAt" to stringSchema,
                "${CoarseTimeFormatsState::class.java.name}#bookedOn" to stringSchema,
                "${CoarseTimeFormatsState::class.java.name}#localDay" to stringSchema,
                "${CoarseTimeFormatsState::class.java.name}#happenedAt" to stringSchema,
                "${CoarseTimeFormatsState::class.java.name}#timeout" to """{"type":"integer","format":"int64"}""",
                "${CoarseTimeFormatsState::class.java.name}#calDay" to stringSchema,
            ),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(CoarseTimeFormatsState::class.java)).defs.assert().isNotEmpty()
        warnings.assert().isEmpty()

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${ConstTimeState::class.java.name}#opensAt" to stringSchema),
            ).complete(stateFragment(ConstTimeState::class.java))
        }.message.assert().contains("read back a different value than it wrote")

        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${PlainParamOpaquePropertyState::class.java.name}#tag" to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(PlainParamOpaquePropertyState::class.java)).defs.assert().isNotEmpty()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(NestedPlainParamValue::class.java.name to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(NestedPlainParamState::class.java)).defs.assert().isNotEmpty()
        warnings.assert().isEmpty()

        val unconfirmedWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${PlainParamConstPropertyState::class.java.name}#tag" to stringSchema),
            WrittenModels(),
            unconfirmedWarnings::add,
        ).complete(stateFragment(PlainParamConstPropertyState::class.java))
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${IgnoredParamPropertyState::class.java.name}#held" to stringSchema),
            WrittenModels(),
            unconfirmedWarnings::add,
        ).complete(stateFragment(IgnoredParamPropertyState::class.java))
        unconfirmedWarnings.assert().hasSize(2)
    }

    @Test
    fun `property-level member loss, unwrapped constant reader, and broken property beside a clock getter are all refused`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${OrderLossyPriceState::class.java.name}#price" to """{"type":"integer","format":"int64"}"""),
            ).complete(stateFragment(OrderLossyPriceState::class.java))
        }.message.assert().contains("does not preserve member currency")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${MutableLossyPriceState::class.java.name}#price" to """{"type":"integer","format":"int64"}"""),
            ).complete(stateFragment(MutableLossyPriceState::class.java))
        }.message.assert().contains("does not preserve member currency")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${ConstDecimalState::class.java.name}#amount" to stringSchema),
            ).complete(stateFragment(ConstDecimalState::class.java))
        }.message.assert().contains("read back a different value than it wrote")

        val opaqueWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${PrivateOpaquePropertyState::class.java.name}#tag" to stringSchema),
            WrittenModels(),
            opaqueWarnings::add,
        ).complete(stateFragment(PrivateOpaquePropertyState::class.java))
        opaqueWarnings.assert().hasSize(1)
        opaqueWarnings.single().assert().contains("${PrivateOpaquePropertyState::class.java.name}#tag")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${UnwrappedInner::class.java.name}#code" to stringSchema),
            ).complete(stateFragment(UnwrappedConstPropertyState::class.java))
        }.message.assert().contains("read back a different value than it wrote")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${WrapperConstState::class.java.name}#code" to stringSchema),
            ).complete(stateFragment(WrapperConstHolder::class.java))
        }.message.assert().contains("read back a different value than it wrote")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${ClockedOwnerBrokenPropState::class.java.name}#value" to stringSchema),
            ).complete(stateFragment(ClockedOwnerBrokenPropState::class.java))
        }.message.assert().contains("read back a different value than it wrote")
    }

    companion object {
        private val COUNTER = AtomicInteger(0)
    }
}
