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

    interface AnyEntry {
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

    class LateinitOwnerState(
        val id: String,
        @get:JsonSerialize(using = OpaqueTagWriter::class)
        @param:JsonDeserialize(using = OpaqueTagReader::class)
        val tag: OpaqueTag? = null,
    ) {
        lateinit var extra: String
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
        warnings.assert().isEmpty()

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

        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${LateinitOwnerState::class.java.name}#tag" to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(LateinitOwnerState::class.java)).defs.assert().isNotEmpty()
        warnings.assert().isEmpty()
    }

    companion object {
        private val COUNTER = AtomicInteger(0)
    }
}
