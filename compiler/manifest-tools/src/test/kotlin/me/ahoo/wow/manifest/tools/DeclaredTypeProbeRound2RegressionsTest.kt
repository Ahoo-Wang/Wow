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
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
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
import tools.jackson.databind.ser.std.ToStringSerializer
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Optional

/**
 * Round 2 regression tests for [me.ahoo.wow.manifest.tools.probe.DeclaredTypeProbe] and custom-reader probing
 * (#10389): F11 (default-reader & non-synthetic refusals), F2 (hyphenated/arbitrary-exception String codecs),
 * F12 (single-leaf container/nested loss), F13 (retry-winning sample member checks & mismatch refusal),
 * F14 (Java record enum/sealed properties), F15 (`@JsonAnySetter` content reader), F4 (container enum/subtype
 * enumeration & aliased enum constants), and F16 (written unsampleable member on custom-read class).
 */
class DeclaredTypeProbeRound2RegressionsTest {
    private val stringSchema = """{"type":"string"}"""
    private val objectSchema = """{"type":"object"}"""
    private val arraySchema = """{"type":"array","items":{"type":"string"}}"""

    // --- F11: missing or broken reader on non-synthetic values / default Jackson readers must be refused ---
    class ToStringLongOrder(
        val id: String,
        @field:JsonSerialize(using = ToStringSerializer::class)
        val orderNo: Long,
    )

    enum class Level { LOW, HIGH }

    class LowerLevelWriter : ValueSerializer<Level>() {
        override fun serialize(value: Level, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.name.lowercase())
        }
    }

    class LowerOnlyLevelWriter : ValueSerializer<LowerOnlyLevel>() {
        override fun serialize(value: LowerOnlyLevel, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.name.lowercase())
        }
    }

    @JsonSerialize(using = LowerOnlyLevelWriter::class)
    enum class LowerOnlyLevel { LOW, HIGH }

    class LowerOnlyLevelState(val id: String, val level: LowerOnlyLevel)

    class ValueOfLevelReader : ValueDeserializer<Level>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Level = Level.valueOf(p.string)
    }

    class ValueOfLevelState(
        val id: String,
        @param:JsonSerialize(using = LowerLevelWriter::class)
        @param:JsonDeserialize(using = ValueOfLevelReader::class)
        val level: Level,
    )

    class DmyDateWriter : ValueSerializer<LocalDate>() {
        override fun serialize(value: LocalDate, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.format(DateTimeFormatter.ofPattern("dd/MM/yyyy")))
        }
    }

    class PatternDateState(
        val id: String,
        @param:JsonSerialize(using = DmyDateWriter::class)
        val day: LocalDate,
    )

    class ObjectForStringWriter : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeStringProperty("v", value)
            gen.writeEndObject()
        }
    }

    class StringWrittenAsObjectState(
        val id: String,
        @param:JsonSerialize(using = ObjectForStringWriter::class)
        val label: String,
    )

    @Test
    fun `F11 refuses missing or broken readers on Long-as-string, lowercase enum, valueOf enum, patterned date, and String without reader`() {
        assertThrows<IllegalStateException>("ToStringLongOrder") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${ToStringLongOrder::class.java.name}#orderNo" to stringSchema)
            )
                .complete(stateFragment(ToStringLongOrder::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("LowerOnlyLevel") {
            SchemaIntrospector(javaClass.classLoader, mapOf(LowerOnlyLevel::class.java.name to stringSchema))
                .complete(stateFragment(LowerOnlyLevelState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("ValueOfLevelState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${ValueOfLevelState::class.java.name}#level" to stringSchema)
            )
                .complete(stateFragment(ValueOfLevelState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("PatternDateState") {
            SchemaIntrospector(javaClass.classLoader, mapOf("${PatternDateState::class.java.name}#day" to stringSchema))
                .complete(stateFragment(PatternDateState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("StringWrittenAsObjectState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${StringWrittenAsObjectState::class.java.name}#label" to objectSchema),
            ).complete(stateFragment(StringWrittenAsObjectState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")
    }

    // --- F2: hyphenated split String codec passes on retry; custom-prefix check/error warns instead of refusing ---
    class SkuWriter : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            val (brand, no) = value.split("-")
            gen.writeStartObject()
            gen.writeStringProperty("brand", brand)
            gen.writeStringProperty("no", no)
            gen.writeEndObject()
        }
    }

    class SkuReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String {
            val node = ctxt.readTree(p)
            return "${node.get("brand").asString()}-${node.get("no").asString()}"
        }
    }

    data class SkuOrder(
        val id: String,
        @param:JsonSerialize(using = SkuWriter::class)
        @param:JsonDeserialize(using = SkuReader::class)
        val sku: String,
    )

    class CheckPrefixWriter : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            check(value.startsWith("ACME-")) { "expected ACME-" }
            gen.writeString(value)
        }
    }

    class CheckPrefixReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String {
            val v = p.string
            check(v.startsWith("ACME-")) { "expected ACME-" }
            return v
        }
    }

    data class CustomCheckOrder(
        val id: String,
        @param:JsonSerialize(using = CheckPrefixWriter::class)
        @param:JsonDeserialize(using = CheckPrefixReader::class)
        val code: String,
    )

    @Test
    fun `F2 retries hyphenated String codec cleanly and warns on custom check-throwing String codec`() {
        val skuWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${SkuOrder::class.java.name}#sku" to objectSchema),
            WrittenModels(),
            skuWarnings::add,
        ).complete(stateFragment(SkuOrder::class.java))
        skuWarnings.assert().isEmpty()

        val customWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${CustomCheckOrder::class.java.name}#code" to stringSchema),
            WrittenModels(),
            customWarnings::add,
        ).complete(stateFragment(CustomCheckOrder::class.java))
        customWarnings.any { "${CustomCheckOrder::class.java.name}#code" in it }.assert().isTrue()
    }

    // --- F12: partial loss inside List/Map/Optional element and nested object member ---
    data class Line(val sku: String, val note: String)

    class SkuOnlyListWriter : ValueSerializer<List<Line>>() {
        override fun serialize(value: List<Line>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartArray()
            value.forEach { gen.writeString(it.sku) }
            gen.writeEndArray()
        }
    }

    class SkuOnlyListReader : ValueDeserializer<List<Line>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): List<Line> {
            val node = ctxt.readTree(p)
            return (0 until node.size()).map { Line(node.get(it).asString(), "") }
        }
    }

    class LossyListPropOrder(
        val id: String,
        @param:JsonSerialize(using = SkuOnlyListWriter::class)
        @param:JsonDeserialize(using = SkuOnlyListReader::class)
        val lines: List<Line>,
    )

    class SkuOnlyMapWriter : ValueSerializer<Map<String, Line>>() {
        override fun serialize(value: Map<String, Line>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            value.forEach { (k, v) -> gen.writeStringProperty(k, v.sku) }
            gen.writeEndObject()
        }
    }

    class SkuOnlyMapReader : ValueDeserializer<Map<String, Line>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Map<String, Line> {
            val node = ctxt.readTree(p)
            val result = LinkedHashMap<String, Line>()
            node.properties().forEach { (k, v) -> result[k] = Line(v.asString(), "") }
            return result
        }
    }

    class LossyMapPropOrder(
        val id: String,
        @param:JsonSerialize(using = SkuOnlyMapWriter::class)
        @param:JsonDeserialize(using = SkuOnlyMapReader::class)
        val lines: Map<String, Line>,
    )

    class SkuOnlyOptWriter : ValueSerializer<Optional<Line>>() {
        override fun serialize(value: Optional<Line>, gen: JsonGenerator, ctxt: SerializationContext) {
            if (value.isPresent) gen.writeString(value.get().sku) else gen.writeNull()
        }
    }

    class SkuOnlyOptReader : ValueDeserializer<Optional<Line>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Optional<Line> =
            Optional.of(Line(p.string, ""))
    }

    class LossyOptPropOrder(
        val id: String,
        @param:JsonSerialize(using = SkuOnlyOptWriter::class)
        @param:JsonDeserialize(using = SkuOnlyOptReader::class)
        val line: Optional<Line>,
    )

    data class Address(val city: String, val zip: String)

    class DropZipLedgerWriter : ValueSerializer<DropZipLedger>() {
        override fun serialize(value: DropZipLedger, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("${value.owner}|${value.address.city}")
        }
    }

    class DropZipLedgerReader : ValueDeserializer<DropZipLedger>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): DropZipLedger {
            val (owner, city) = p.string.split("|")
            return DropZipLedger(owner, Address(city, "00000"))
        }
    }

    @JsonSerialize(using = DropZipLedgerWriter::class)
    @JsonDeserialize(using = DropZipLedgerReader::class)
    class DropZipLedger(val owner: String, val address: Address)

    class DropZipLedgerState(val id: String, val ledger: DropZipLedger)

    @Test
    fun `F12 refuses partial element loss in List, Map, Optional properties and nested object loss on declared type`() {
        assertThrows<IllegalStateException>("List<Line>") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${LossyListPropOrder::class.java.name}#lines" to arraySchema)
            )
                .complete(stateFragment(LossyListPropOrder::class.java))
        }.message.assert().contains("does not preserve member note")

        assertThrows<IllegalStateException>("Map<String, Line>") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${LossyMapPropOrder::class.java.name}#lines" to objectSchema)
            )
                .complete(stateFragment(LossyMapPropOrder::class.java))
        }.message.assert().contains("does not preserve member note")

        assertThrows<IllegalStateException>("Optional<Line>") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${LossyOptPropOrder::class.java.name}#line" to stringSchema)
            )
                .complete(stateFragment(LossyOptPropOrder::class.java))
        }.message.assert().contains("does not preserve member note")

        assertThrows<IllegalStateException>("DropZipLedger") {
            SchemaIntrospector(javaClass.classLoader, mapOf(DropZipLedger::class.java.name to stringSchema))
                .complete(stateFragment(DropZipLedgerState::class.java))
        }.message.assert().contains("does not preserve member address.zip")
    }

    // --- F13: retry-winning sample runs member check AND proven mismatch on retry sample refuses ---
    class CountryWithRegionReader : ValueDeserializer<CountryWithRegion>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CountryWithRegion {
            val code = p.string
            require(code.length == 2) { "need ISO-2" }
            return CountryWithRegion(code)
        }
    }

    @JsonDeserialize(using = CountryWithRegionReader::class)
    class CountryWithRegion(@JsonValue val code: String) {
        var region: String = ""
    }

    class CountryWithRegionState(val id: String, val country: CountryWithRegion)

    class LowerCasingCountryReader : ValueDeserializer<LowerCasingCountry>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): LowerCasingCountry {
            val code = p.string
            require(code.length == 2) { "need ISO-2" }
            return LowerCasingCountry(code.lowercase())
        }
    }

    @JsonDeserialize(using = LowerCasingCountryReader::class)
    data class LowerCasingCountry(@JsonValue val code: String)

    class LowerCasingCountryState(val id: String, val country: LowerCasingCountry)

    @Test
    fun `F13 checks mutable members on the retry-winning sample and refuses proven mismatches on retry`() {
        assertThrows<IllegalStateException>("CountryWithRegion") {
            SchemaIntrospector(javaClass.classLoader, mapOf(CountryWithRegion::class.java.name to stringSchema))
                .complete(stateFragment(CountryWithRegionState::class.java))
        }.message.assert().contains("does not preserve mutable member region")

        assertThrows<IllegalStateException>("LowerCasingCountry") {
            SchemaIntrospector(javaClass.classLoader, mapOf(LowerCasingCountry::class.java.name to stringSchema))
                .complete(stateFragment(LowerCasingCountryState::class.java))
        }.message.assert().contains("read back a different value than it wrote")
    }

    // --- F14: Java records with declared enum / sealed properties are probed and refused when broken ---
    @Test
    fun `F14 probes enum and sealed properties on Java records`() {
        assertThrows<IllegalStateException>("EnumOrder") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${JavaDeclaredRecord.EnumOrder::class.java.name}#level" to stringSchema),
            ).complete(stateFragment(JavaDeclaredRecord.EnumOrder::class.java))
        }.message.assert().contains("enum constant HIGH", "broken level")

        assertThrows<IllegalStateException>("SealedOrder") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${JavaDeclaredRecord.SealedOrder::class.java.name}#kind" to stringSchema),
            ).complete(stateFragment(JavaDeclaredRecord.SealedOrder::class.java))
        }.message.assert().contains("subtype ${JavaDeclaredRecord.SecondLeaf::class.java.name}", "broken sealed")
    }

    // --- F15: @JsonAnySetter with throwing contentUsing reader is exercised and refused ---
    class AnyBadgeWriter : ValueSerializer<AnyBadge>() {
        override fun serialize(value: AnyBadge, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNumber(value.rank)
        }
    }

    @JsonSerialize(using = AnyBadgeWriter::class)
    data class AnyBadge(val rank: Int)

    class ThrowingAnyBadgeReader : ValueDeserializer<AnyBadge>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): AnyBadge {
            throw IllegalStateException("broken any-setter content reader")
        }
    }

    class ThrowingAnySetterState(val id: String) {
        private val extras = LinkedHashMap<String, AnyBadge>()

        @JsonAnyGetter
        fun all(): Map<String, AnyBadge> = extras

        @JsonAnySetter
        @JsonDeserialize(contentUsing = ThrowingAnyBadgeReader::class)
        fun put(name: String, badge: AnyBadge) {
            extras[name] = badge
        }
    }

    @Test
    fun `F15 exercises and refuses a throwing @JsonAnySetter content reader`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(AnyBadge::class.java.name to """{"type":"integer","format":"int32"}"""),
            ).complete(stateFragment(ThrowingAnySetterState::class.java))
        }.message.assert().contains("broken any-setter content reader")
    }

    // --- F4: enum/subtype enumeration inside List/Set/Map/Array and aliased enum constants ---
    class FallbackLowReader : ValueDeserializer<Level>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Level {
            p.string
            return Level.LOW
        }
    }

    class LevelListState(
        val id: String,
        @param:JsonSerialize(contentUsing = LowerLevelWriter::class)
        @param:JsonDeserialize(contentUsing = FallbackLowReader::class)
        val levels: List<Level>,
    )

    class LevelSetState(
        val id: String,
        @param:JsonSerialize(contentUsing = LowerLevelWriter::class)
        @param:JsonDeserialize(contentUsing = FallbackLowReader::class)
        val levels: Set<Level>,
    )

    class LevelMapState(
        val id: String,
        @param:JsonSerialize(contentUsing = LowerLevelWriter::class)
        @param:JsonDeserialize(contentUsing = FallbackLowReader::class)
        val levels: Map<String, Level>,
    )

    class LevelArrayState(
        val id: String,
        @param:JsonSerialize(contentUsing = LowerLevelWriter::class)
        @param:JsonDeserialize(contentUsing = FallbackLowReader::class)
        val levels: Array<Level>,
    )

    enum class Priority { LOW, HIGH, URGENT }

    class AliasedPriorityWriter : ValueSerializer<Priority>() {
        override fun serialize(value: Priority, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(if (value == Priority.LOW) "low" else "high")
        }
    }

    class AliasedPriorityReader : ValueDeserializer<Priority>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Priority =
            if (p.string == "low") Priority.LOW else Priority.HIGH
    }

    class AliasedPriorityTypeWriter : ValueSerializer<AliasedPriority>() {
        override fun serialize(value: AliasedPriority, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(if (value == AliasedPriority.LOW) "low" else "high")
        }
    }

    class AliasedPriorityTypeReader : ValueDeserializer<AliasedPriority>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): AliasedPriority =
            if (p.string == "low") AliasedPriority.LOW else AliasedPriority.HIGH
    }

    @JsonSerialize(using = AliasedPriorityTypeWriter::class)
    @JsonDeserialize(using = AliasedPriorityTypeReader::class)
    enum class AliasedPriority { LOW, HIGH, URGENT }

    class AliasedPriorityState(val id: String, val priority: AliasedPriority)

    class AliasedPriorityPropState(
        val id: String,
        @param:JsonSerialize(using = AliasedPriorityWriter::class)
        @param:JsonDeserialize(using = AliasedPriorityReader::class)
        val priority: Priority,
    )

    @Test
    fun `F4 enumerates enum constants inside List, Set, Map, Array and refuses aliased enum constants`() {
        val levelOverrides = mapOf(
            "${LevelListState::class.java.name}#levels" to arraySchema,
            "${LevelSetState::class.java.name}#levels" to arraySchema,
            "${LevelMapState::class.java.name}#levels" to objectSchema,
            "${LevelArrayState::class.java.name}#levels" to arraySchema,
        )
        listOf(
            LevelListState::class.java,
            LevelSetState::class.java,
            LevelMapState::class.java,
            LevelArrayState::class.java,
        ).forEach { stateClass ->
            assertThrows<IllegalStateException>(stateClass.simpleName) {
                SchemaIntrospector(javaClass.classLoader, levelOverrides).complete(stateFragment(stateClass))
            }.message.assert().contains("enum constant HIGH")
        }

        assertThrows<IllegalStateException>("AliasedPriority type") {
            SchemaIntrospector(javaClass.classLoader, mapOf(AliasedPriority::class.java.name to stringSchema))
                .complete(stateFragment(AliasedPriorityState::class.java))
        }.message.assert().contains("enum constant URGENT")

        assertThrows<IllegalStateException>("AliasedPriority property") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${AliasedPriorityPropState::class.java.name}#priority" to stringSchema),
            ).complete(stateFragment(AliasedPriorityPropState::class.java))
        }.message.assert().contains("enum constant URGENT")
    }

    // --- F16: written unsampleable member on custom-read class warns on state and event ---
    class OnlyAbc(val raw: String) {
        init {
            require(raw == "ABC") { "only ABC" }
        }
    }

    class WrittenOnlyAbcStateTagReader : ValueDeserializer<WrittenOnlyAbcStateTag>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): WrittenOnlyAbcStateTag {
            val node = ctxt.readTree(p)
            return WrittenOnlyAbcStateTag(node.get("label")?.asString() ?: "t")
        }
    }

    @JsonDeserialize(using = WrittenOnlyAbcStateTagReader::class)
    class WrittenOnlyAbcStateTag(val label: String = "t") {
        var code: OnlyAbc = OnlyAbc("ABC")
    }

    class WrittenOnlyAbcState(val id: String, val tag: WrittenOnlyAbcStateTag)

    class WrittenOnlyAbcEventTagReader : ValueDeserializer<WrittenOnlyAbcEventTag>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): WrittenOnlyAbcEventTag {
            val node = ctxt.readTree(p)
            return WrittenOnlyAbcEventTag(node.get("label")?.asString() ?: "t", OnlyAbc("ABC"))
        }
    }

    @JsonDeserialize(using = WrittenOnlyAbcEventTagReader::class)
    class WrittenOnlyAbcEventTag(val label: String, val code: OnlyAbc)

    class WrittenOnlyAbcEvent(val id: String, val tag: WrittenOnlyAbcEventTag)

    @Test
    fun `F16 warns when a written member of a custom-read class cannot be given a distinct sample on state or event`() {
        val stateWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), stateWarnings::add)
            .complete(stateFragment(WrittenOnlyAbcState::class.java))
        stateWarnings.any { "${WrittenOnlyAbcStateTag::class.java.name}#code" in it }.assert().isTrue()

        val eventWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), eventWarnings::add)
            .complete(eventFragment(WrittenOnlyAbcEvent::class.java))
        eventWarnings.any { "${WrittenOnlyAbcEventTag::class.java.name}#code" in it }.assert().isTrue()
    }
}
