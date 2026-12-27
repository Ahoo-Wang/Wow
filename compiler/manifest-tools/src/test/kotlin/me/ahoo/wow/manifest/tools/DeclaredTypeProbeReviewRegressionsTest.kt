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

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.commandFragment
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.eventFragment
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import java.util.Optional

/**
 * Regression tests for Round 1 blind-review findings (F1..F10) on #10389.
 */
class DeclaredTypeProbeReviewRegressionsTest {
    private val stringSchema = """{"type":"string"}"""
    private val int64Schema = """{"type":"integer","format":"int64"}"""

    // --- F1: declared type dropping List / Set / Map / array / Optional members ---
    class LossyLedgerWriter : ValueSerializer<LossyLedger>() {
        override fun serialize(value: LossyLedger, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.owner)
        }
    }

    class LossyLedgerReader : ValueDeserializer<LossyLedger>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): LossyLedger =
            LossyLedger(p.string, emptyList())
    }

    @JsonSerialize(using = LossyLedgerWriter::class)
    @JsonDeserialize(using = LossyLedgerReader::class)
    class LossyLedger(val owner: String, val lines: List<Long>)

    class LossyLedgerState(val id: String, val ledger: LossyLedger)

    class LossyMutableCollectionsWriter : ValueSerializer<LossyMutableCollections>() {
        override fun serialize(value: LossyMutableCollections, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.owner)
        }
    }

    class LossyMutableCollectionsReader : ValueDeserializer<LossyMutableCollections>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): LossyMutableCollections =
            LossyMutableCollections(p.string)
    }

    @JsonSerialize(using = LossyMutableCollectionsWriter::class)
    @JsonDeserialize(using = LossyMutableCollectionsReader::class)
    class LossyMutableCollections(val owner: String) {
        var tags: Set<String> = emptySet()
        var meta: Map<String, Long> = emptyMap()
    }

    class LossyMutableCollectionsState(val id: String, val value: LossyMutableCollections)

    class LossyArrayOptWriter : ValueSerializer<LossyArrayOpt>() {
        override fun serialize(value: LossyArrayOpt, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.owner)
        }
    }

    class LossyArrayOptReader : ValueDeserializer<LossyArrayOpt>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): LossyArrayOpt =
            LossyArrayOpt(p.string, LongArray(0), Optional.empty())
    }

    @JsonSerialize(using = LossyArrayOptWriter::class)
    @JsonDeserialize(using = LossyArrayOptReader::class)
    class LossyArrayOpt(val owner: String, val ids: LongArray, val note: Optional<String>)

    class LossyArrayOptState(val id: String, val value: LossyArrayOpt)

    class PropLossyLedgerWriter : ValueSerializer<PlainLedger>() {
        override fun serialize(value: PlainLedger, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.owner)
        }
    }

    class PropLossyLedgerReader : ValueDeserializer<PlainLedger>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PlainLedger =
            PlainLedger(p.string, emptyList())
    }

    class PlainLedger(val owner: String, val lines: List<Long>)

    class PropLossyLedgerState(
        val id: String,
        @param:JsonSerialize(using = PropLossyLedgerWriter::class)
        @param:JsonDeserialize(using = PropLossyLedgerReader::class)
        val ledger: PlainLedger,
    )

    @Test
    fun `F1 refuses declared types and properties that drop List, Set, Map, array, or Optional members`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(LossyLedger::class.java.name to stringSchema))
                .complete(eventFragment(LossyLedgerState::class.java))
        }.message.assert().contains("does not preserve member lines")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(LossyMutableCollections::class.java.name to stringSchema))
                .complete(stateFragment(LossyMutableCollectionsState::class.java))
        }.message.assert().contains("does not preserve mutable member")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(LossyArrayOpt::class.java.name to stringSchema))
                .complete(stateFragment(LossyArrayOptState::class.java))
        }.message.assert().contains("does not preserve member ids")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${PropLossyLedgerState::class.java.name}#ledger" to stringSchema),
            ).complete(stateFragment(PropLossyLedgerState::class.java))
        }.message.assert().contains("does not preserve member lines")
    }

    // --- F2: format-checking String properties and declared types ---
    class CountryStringWriter : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            require(value.length == 2) { "country must be 2 chars" }
            gen.writeString(value)
        }
    }

    class CountryStringReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String {
            val text = p.string
            require(text.length == 2) { "country must be 2 chars" }
            return text
        }
    }

    class NumericStringWriter : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNumber(value.toLong())
        }
    }

    class NumericStringReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String = p.longValue.toString()
    }

    data class CountryOrder(
        val id: String,
        @param:JsonSerialize(using = CountryStringWriter::class)
        @param:JsonDeserialize(using = CountryStringReader::class)
        val country: String,
    )

    data class NumericOrder(
        val id: String,
        @param:JsonSerialize(using = NumericStringWriter::class)
        @param:JsonDeserialize(using = NumericStringReader::class)
        val numericCode: String,
    )

    class CountryCodeReader : ValueDeserializer<CountryCode>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CountryCode {
            val text = p.string
            require(text.length == 2) { "expected ISO-2" }
            return CountryCode(text)
        }
    }

    @JsonDeserialize(using = CountryCodeReader::class)
    data class CountryCode(@JsonValue val code: String)

    class StrictPrefixReader : ValueDeserializer<StrictPrefixCode>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): StrictPrefixCode {
            val text = p.string
            require(text.startsWith("ACME-")) { "must start with ACME-" }
            return StrictPrefixCode(text)
        }
    }

    @JsonDeserialize(using = StrictPrefixReader::class)
    data class StrictPrefixCode(@JsonValue val code: String)

    class FormatTypesState(val id: String, val country: CountryCode, val strict: StrictPrefixCode)

    @Test
    fun `F2 retries format-validating String codecs with standard shapes and warns on custom formats instead of refusing`() {
        val orderWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${CountryOrder::class.java.name}#country" to stringSchema),
            WrittenModels(),
            orderWarnings::add,
        ).complete(stateFragment(CountryOrder::class.java))
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${NumericOrder::class.java.name}#numericCode" to int64Schema),
            WrittenModels(),
            orderWarnings::add,
        ).complete(stateFragment(NumericOrder::class.java))
        orderWarnings.assert().isEmpty()

        val typeWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                CountryCode::class.java.name to stringSchema,
                StrictPrefixCode::class.java.name to stringSchema,
            ),
            WrittenModels(),
            typeWarnings::add,
        ).complete(stateFragment(FormatTypesState::class.java))
        typeWarnings.any { StrictPrefixCode::class.java.name in it }.assert().isTrue()
        typeWarnings.any { CountryCode::class.java.name in it }.assert().isFalse()
    }

    // --- F3: member loss behind non-public constructor warns instead of passing silently ---
    class PrivateMoneyWriter : ValueSerializer<PrivateMoney>() {
        override fun serialize(value: PrivateMoney, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNumber(value.cents)
        }
    }

    class PrivateMoneyReader : ValueDeserializer<PrivateMoney>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PrivateMoney =
            PrivateMoney.of(p.longValue, "CNY")
    }

    @JsonSerialize(using = PrivateMoneyWriter::class)
    @JsonDeserialize(using = PrivateMoneyReader::class)
    class PrivateMoney private constructor(val cents: Long, val currency: String) {
        companion object {
            fun of(cents: Long, currency: String): PrivateMoney = PrivateMoney(cents, currency)
        }
    }

    class PrivateMoneyState(val id: String, val money: PrivateMoney)

    @Test
    fun `F3 warns when a declared type behind a private constructor loses a member across round trip`() {
        val warnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(PrivateMoney::class.java.name to int64Schema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(PrivateMoneyState::class.java))
        warnings.any { PrivateMoney::class.java.name in it && "non-public constructor" in it }.assert().isTrue()
    }

    // --- F4: every enum constant and every sealed subtype leaf is probed ---
    class FallbackLevelWriter : ValueSerializer<FallbackLevel>() {
        override fun serialize(value: FallbackLevel, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.name.lowercase())
        }
    }

    class FallbackLevelReader : ValueDeserializer<FallbackLevel>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): FallbackLevel {
            val text = p.string
            return FallbackLevel.entries.firstOrNull { it.name == text } ?: FallbackLevel.LOW
        }
    }

    @JsonSerialize(using = FallbackLevelWriter::class)
    @JsonDeserialize(using = FallbackLevelReader::class)
    enum class FallbackLevel { LOW, HIGH }

    class FallbackLevelState(val id: String, val level: FallbackLevel)

    class PropFallbackLevelState(
        val id: String,
        @param:JsonSerialize(using = FallbackLevelWriter::class)
        @param:JsonDeserialize(using = FallbackLevelReader::class)
        val level: FallbackLevel,
    )

    class PartialShapeWriter : ValueSerializer<BrokenSecondShape>() {
        override fun serialize(value: BrokenSecondShape, gen: JsonGenerator, ctxt: SerializationContext) {
            when (value) {
                is BrokenSecondShape.Circle -> gen.writeString("circle:${value.r}")
                is BrokenSecondShape.Square -> gen.writeString("square:${value.side}")
            }
        }
    }

    class PartialShapeReader : ValueDeserializer<BrokenSecondShape>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): BrokenSecondShape {
            val text = p.string
            if (text.startsWith("circle:")) return BrokenSecondShape.Circle(text.removePrefix("circle:").toInt())
            throw IllegalStateException("unsupported shape $text")
        }
    }

    @JsonSerialize(using = PartialShapeWriter::class)
    @JsonDeserialize(using = PartialShapeReader::class)
    sealed interface BrokenSecondShape {
        data class Circle(val r: Int) : BrokenSecondShape
        data class Square(val side: Int) : BrokenSecondShape
    }

    class BrokenSecondShapeState(val id: String, val shape: BrokenSecondShape)

    @Test
    fun `F4 probes every enum constant and every sealed subtype leaf`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(FallbackLevel::class.java.name to stringSchema))
                .complete(stateFragment(FallbackLevelState::class.java))
        }.message.assert().contains("enum constant HIGH")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${PropFallbackLevelState::class.java.name}#level" to stringSchema),
            ).complete(stateFragment(PropFallbackLevelState::class.java))
        }.message.assert().contains("enum constant HIGH")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(BrokenSecondShape::class.java.name to stringSchema))
                .complete(stateFragment(BrokenSecondShapeState::class.java))
        }.message.assert().contains("subtype ${BrokenSecondShape.Square::class.java.name}", "unsupported shape")
    }

    // --- F5: contentUsing on List / Map / Optional holding declared type ---
    class ContactWriter : ValueSerializer<Contact>() {
        override fun serialize(value: Contact, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNumber(value.code)
        }
    }

    class BrokenContactReader : ValueDeserializer<Contact>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Contact {
            throw IllegalStateException("broken content reader")
        }
    }

    @JsonSerialize(using = ContactWriter::class)
    sealed interface Contact {
        val code: Int

        data class Numbered(override val code: Int) : Contact
    }

    class ContentListState(
        val id: String,
        @param:JsonDeserialize(contentUsing = BrokenContactReader::class)
        val refs: List<Contact>,
    )

    class ContentMapState(
        val id: String,
        @param:JsonDeserialize(contentUsing = BrokenContactReader::class)
        val refs: Map<String, Contact>,
    )

    class ContentOptionalState(
        val id: String,
        @param:JsonDeserialize(contentUsing = BrokenContactReader::class)
        val ref: Optional<Contact>,
    )

    @Test
    fun `F5 probes declared types held in List, Map, and Optional read by contentUsing`() {
        val overrides = mapOf(Contact::class.java.name to """{"type":"integer","format":"int32"}""")
        listOf(
            ContentListState::class.java,
            ContentMapState::class.java,
            ContentOptionalState::class.java,
        ).forEach { stateClass ->
            assertThrows<IllegalStateException>(stateClass.simpleName) {
                SchemaIntrospector(javaClass.classLoader, overrides).complete(stateFragment(stateClass))
            }.message.assert().contains("broken content reader")
        }
    }

    // --- F6: ignored unsampleable member on custom-read class warns on state and event ---
    class StrictUpCode(val raw: String) {
        init {
            require(raw == "ABC") { "only ABC" }
        }
    }

    class CustomTagReader : ValueDeserializer<CustomTag>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomTag {
            val node = p.readValueAsTree<tools.jackson.databind.JsonNode>()
            return CustomTag(node.get("label")?.asString() ?: "t")
        }
    }

    @JsonDeserialize(using = CustomTagReader::class)
    class CustomTag(val label: String = "t") {
        @JsonIgnore
        var code: StrictUpCode = StrictUpCode("ABC")
    }

    class CustomTagState(val id: String, val tag: CustomTag)

    class CustomEventTagReader : ValueDeserializer<CustomEventTag>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomEventTag {
            val node = p.readValueAsTree<tools.jackson.databind.JsonNode>()
            return CustomEventTag(node.get("label")?.asString() ?: "t", StrictUpCode("ABC"))
        }
    }

    @JsonDeserialize(using = CustomEventTagReader::class)
    class CustomEventTag(val label: String, @field:JsonIgnore @get:JsonIgnore val code: StrictUpCode)

    class CustomEventTagPayload(val id: String, val tag: CustomEventTag)

    @Test
    fun `F6 warns when an ignored member of a custom-read class cannot be given a distinct sample on state or event`() {
        val stateWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), stateWarnings::add)
            .complete(stateFragment(CustomTagState::class.java))
        stateWarnings.any { "${CustomTag::class.java.name}#code" in it }.assert().isTrue()

        val eventWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), eventWarnings::add)
            .complete(eventFragment(CustomEventTagPayload::class.java))
        eventWarnings.any { "${CustomEventTag::class.java.name}#code" in it }.assert().isTrue()
    }

    // --- F7: command declared type dropping a member is refused ---
    class LossyPriceWriter : ValueSerializer<LossyPrice>() {
        override fun serialize(value: LossyPrice, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNumber(value.cents)
        }
    }

    class LossyPriceReader : ValueDeserializer<LossyPrice>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): LossyPrice =
            LossyPrice("USD", p.longValue)
    }

    @JsonSerialize(using = LossyPriceWriter::class)
    @JsonDeserialize(using = LossyPriceReader::class)
    data class LossyPrice(val currency: String, val cents: Long)

    class LossyPriceCommand(val id: String, val price: LossyPrice)

    @Test
    fun `F7 refuses a command declared type whose custom codec drops a member`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(LossyPrice::class.java.name to int64Schema))
                .complete(commandFragment(LossyPriceCommand::class.java))
        }.message.assert().contains("does not preserve member currency")
    }

    // --- F10: serializer writing null for a non-null trusted sample is refused ---
    class NullWritingSerializer : ValueSerializer<NullWrittenValue>() {
        override fun serialize(value: NullWrittenValue, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNull()
        }
    }

    class NullReadingDeserializer : ValueDeserializer<NullWrittenValue>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NullWrittenValue? = null
    }

    @JsonSerialize(using = NullWritingSerializer::class)
    @JsonDeserialize(using = NullReadingDeserializer::class)
    data class NullWrittenValue(val code: String)

    class NullWrittenState(val id: String, val value: NullWrittenValue)

    @Test
    fun `F10 refuses a declared type whose serializer writes null for a non-null trusted sample`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(NullWrittenValue::class.java.name to stringSchema))
                .complete(stateFragment(NullWrittenState::class.java))
        }.message.assert().contains("read back null")
    }
}
