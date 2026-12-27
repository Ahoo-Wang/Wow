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
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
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
import tools.jackson.databind.util.StdConverter
import java.math.BigDecimal
import java.util.Currency
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

/**
 * Round 3 regression tests for [me.ahoo.wow.manifest.tools.probe.DeclaredTypeProbe] (#10389):
 * F18 (sibling property failures & map-key synthetic text), F19 (polymorphic owners, multi-arg/delegate creators,
 * validating value classes), F20 (shape-mismatched converter delegate), and F21 (map-key loss at type & property
 * level).
 */
class DeclaredTypeProbeRound3RegressionsTest {
    private val stringSchema = """{"type":"string"}"""
    private val objectSchema = """{"type":"object"}"""
    private val arraySchema = """{"type":"array","items":{"type":"integer","format":"int64"}}"""

    // --- F18: sibling property failure & synthetic map key text ---
    class StrictCountryReader : ValueDeserializer<StrictCountry>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): StrictCountry {
            val code = p.string
            require(code.length == 2) { "need ISO-2" }
            return StrictCountry(code)
        }
    }

    @JsonDeserialize(using = StrictCountryReader::class)
    data class StrictCountry(@JsonValue val code: String)

    class LongFromStringReader : ValueDeserializer<Long>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Long = p.string.toLong()
    }

    class OrderWithSiblingCountry(
        val id: String,
        val country: StrictCountry,
        @field:JsonSerialize(using = ToStringSerializer::class)
        @param:JsonDeserialize(using = LongFromStringReader::class)
        val no: Long,
    )

    class Iso2StringWriter : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            require(value.length == 2) { "need ISO-2" }
            gen.writeString(value)
        }
    }

    class Iso2StringReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String {
            val v = p.string
            require(v.length == 2) { "need ISO-2" }
            return v
        }
    }

    class DigitsStringWriter : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNumber(value.toLong())
        }
    }

    class DigitsStringReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String = p.longValue.toString()
    }

    class TwoFormatPropsOrder(
        val id: String,
        @param:JsonSerialize(using = Iso2StringWriter::class)
        @param:JsonDeserialize(using = Iso2StringReader::class)
        val country: String,
        @param:JsonSerialize(using = DigitsStringWriter::class)
        @param:JsonDeserialize(using = DigitsStringReader::class)
        val numericCode: String,
    )

    class CurrencyRatesWriter : ValueSerializer<CurrencyRates>() {
        override fun serialize(value: CurrencyRates, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            value.byCurrency.forEach { (k, v) ->
                Currency.getInstance(k)
                gen.writeStringProperty(k, v.toPlainString())
            }
            gen.writeEndObject()
        }
    }

    class CurrencyRatesReader : ValueDeserializer<CurrencyRates>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CurrencyRates {
            val node = ctxt.readTree(p)
            val result = LinkedHashMap<String, BigDecimal>()
            node.properties().forEach { (k, v) ->
                Currency.getInstance(k)
                result[k] = BigDecimal(v.asString())
            }
            return CurrencyRates(result)
        }
    }

    @JsonSerialize(using = CurrencyRatesWriter::class)
    @JsonDeserialize(using = CurrencyRatesReader::class)
    data class CurrencyRates(val byCurrency: Map<String, BigDecimal>)

    class CurrencyRatesState(val id: String, val rates: CurrencyRates)

    @Test
    fun `F18 warns instead of refusing on sibling property failures and map-key synthetic text`() {
        val siblingWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                StrictCountry::class.java.name to stringSchema,
                "${OrderWithSiblingCountry::class.java.name}#no" to stringSchema,
            ),
            WrittenModels(),
            siblingWarnings::add,
        ).complete(stateFragment(OrderWithSiblingCountry::class.java))
        siblingWarnings.any { "${OrderWithSiblingCountry::class.java.name}#no" in it }.assert().isTrue()

        val twoPropsWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${TwoFormatPropsOrder::class.java.name}#country" to stringSchema,
                "${TwoFormatPropsOrder::class.java.name}#numericCode" to """{"type":"integer","format":"int64"}""",
            ),
            WrittenModels(),
            twoPropsWarnings::add,
        ).complete(stateFragment(TwoFormatPropsOrder::class.java))
        twoPropsWarnings.any { "${TwoFormatPropsOrder::class.java.name}#country" in it }.assert().isTrue()
        twoPropsWarnings.any { "${TwoFormatPropsOrder::class.java.name}#numericCode" in it }.assert().isTrue()

        val mapKeyWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(CurrencyRates::class.java.name to objectSchema),
            WrittenModels(),
            mapKeyWarnings::add,
        ).complete(stateFragment(CurrencyRatesState::class.java))
        mapKeyWarnings.any { CurrencyRates::class.java.name in it }.assert().isTrue()
    }

    // --- F19: polymorphic owner, multi-arg @JsonCreator, and validating value class ---
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(PolyPayment.Card::class, name = "card"))
    sealed interface PolyPayment {
        data class Card(
            @param:JsonSerialize(using = PassStringWriter::class)
            @param:JsonDeserialize(using = Iso2StringReader::class)
            val country: String,
        ) : PolyPayment
    }

    class PassStringWriter : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value)
        }
    }

    class PolyPaymentState(val id: String, val payment: PolyPayment)

    class MoneyObjectWriter : ValueSerializer<CreatorValidatedMoney>() {
        override fun serialize(value: CreatorValidatedMoney, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeStringProperty("currency", value.currency)
            gen.writeNumberProperty("cents", value.cents)
            gen.writeEndObject()
        }
    }

    @JsonSerialize(using = MoneyObjectWriter::class)
    data class CreatorValidatedMoney(val currency: String, val cents: Long) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(
                @JsonProperty("currency") currency: String,
                @JsonProperty("cents") cents: Long,
            ): CreatorValidatedMoney {
                require(currency.length == 3) { "need ISO-3" }
                return CreatorValidatedMoney(currency, cents)
            }
        }
    }

    class CreatorValidatedMoneyState(val id: String, val money: CreatorValidatedMoney)

    class ValidatingTagWriter : ValueSerializer<ValidatingTag>() {
        override fun serialize(value: ValidatingTag, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.raw)
        }
    }

    @JvmInline
    @JsonSerialize(using = ValidatingTagWriter::class)
    value class ValidatingTag(val raw: String) {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): ValidatingTag {
                require(raw.startsWith("ACME-")) { "expected ACME-" }
                return ValidatingTag(raw)
            }
        }
    }

    class ValidatingTagState(val id: String, val tag: ValidatingTag)

    @Test
    fun `F19 recognizes custom readers on polymorphic owners, multi-arg creators, and validating value classes`() {
        val polyWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${PolyPayment.Card::class.java.name}#country" to stringSchema),
            WrittenModels(),
            polyWarnings::add,
        ).complete(stateFragment(PolyPaymentState::class.java))
        polyWarnings.assert().isEmpty()

        val creatorWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(CreatorValidatedMoney::class.java.name to objectSchema),
            WrittenModels(),
            creatorWarnings::add,
        ).complete(stateFragment(CreatorValidatedMoneyState::class.java))
        creatorWarnings.any { CreatorValidatedMoney::class.java.name in it }.assert().isTrue()

        val valueClassWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(ValidatingTag::class.java.name to stringSchema),
            WrittenModels(),
            valueClassWarnings::add,
        ).complete(stateFragment(ValidatingTagState::class.java))
        valueClassWarnings.any { ValidatingTag::class.java.name in it }.assert().isTrue()
    }

    // --- F20: shape-mismatched converter delegate must be refused ---
    data class WirePrice(val currency: String, val cents: Long)

    class TextPriceWriter : ValueSerializer<ConverterPrice>() {
        override fun serialize(value: ConverterPrice, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("${value.cents} ${value.currency}")
        }
    }

    class FromWirePrice : StdConverter<WirePrice, ConverterPrice>() {
        override fun convert(value: WirePrice): ConverterPrice = ConverterPrice(value.currency, value.cents)
    }

    @JsonSerialize(using = TextPriceWriter::class)
    @JsonDeserialize(converter = FromWirePrice::class)
    data class ConverterPrice(val currency: String, val cents: Long)

    class ConverterPriceState(val id: String, val price: ConverterPrice)

    @Test
    fun `F20 refuses a converter whose built-in delegate cannot read the written JSON shape`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(ConverterPrice::class.java.name to stringSchema))
                .complete(stateFragment(ConverterPriceState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")
    }

    // --- F21: map-key loss refused at both type and property level ---
    class ValuesOnlyRatesWriter : ValueSerializer<ValuesOnlyRates>() {
        override fun serialize(value: ValuesOnlyRates, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartArray()
            value.byCurrency.values.forEach { gen.writeNumber(it) }
            gen.writeEndArray()
        }
    }

    class ValuesOnlyRatesReader : ValueDeserializer<ValuesOnlyRates>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): ValuesOnlyRates {
            val node = ctxt.readTree(p)
            val map = LinkedHashMap<String, Long>()
            for (i in 0 until node.size()) {
                map[i.toString()] = node.get(i).asLong()
            }
            return ValuesOnlyRates(map)
        }
    }

    @JsonSerialize(using = ValuesOnlyRatesWriter::class)
    @JsonDeserialize(using = ValuesOnlyRatesReader::class)
    class ValuesOnlyRates(val byCurrency: Map<String, Long>)

    class ValuesOnlyRatesState(val id: String, val rates: ValuesOnlyRates)

    class ValuesOnlyMapWriter : ValueSerializer<Map<String, Long>>() {
        override fun serialize(value: Map<String, Long>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartArray()
            value.values.forEach { gen.writeNumber(it) }
            gen.writeEndArray()
        }
    }

    class ValuesOnlyMapReader : ValueDeserializer<Map<String, Long>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Map<String, Long> {
            val node = ctxt.readTree(p)
            val map = LinkedHashMap<String, Long>()
            for (i in 0 until node.size()) {
                map[i.toString()] = node.get(i).asLong()
            }
            return map
        }
    }

    class ValuesOnlyMapPropState(
        val id: String,
        @param:JsonSerialize(using = ValuesOnlyMapWriter::class)
        @param:JsonDeserialize(using = ValuesOnlyMapReader::class)
        val byCurrency: Map<String, Long>,
    )

    @Test
    fun `F21 refuses map-key loss at both declared type and declared property level`() {
        assertThrows<IllegalStateException>("type level") {
            SchemaIntrospector(javaClass.classLoader, mapOf(ValuesOnlyRates::class.java.name to arraySchema))
                .complete(stateFragment(ValuesOnlyRatesState::class.java))
        }.message.assert().contains("does not preserve member byCurrency.key")

        assertThrows<IllegalStateException>("property level") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${ValuesOnlyMapPropState::class.java.name}#byCurrency" to arraySchema),
            ).complete(stateFragment(ValuesOnlyMapPropState::class.java))
        }.message.assert().contains("does not preserve member key")
    }

    // --- F18 (Round 4): pathless sibling StreamReadException, owner @JsonCreator, any-setter sibling, keyUsing ---
    class RawNumberStringWriter : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNumber(value)
        }
    }

    class RawNumberStringReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String = p.decimalValue.toPlainString()
    }

    class OrderWithRawSibling(
        val id: String,
        @param:JsonSerialize(using = RawNumberStringWriter::class)
        @param:JsonDeserialize(using = RawNumberStringReader::class)
        val amount: String,
        @field:JsonSerialize(using = ToStringSerializer::class)
        @param:JsonDeserialize(using = LongFromStringReader::class)
        val no: Long,
    )

    class OwnerCreatorOrder(
        val id: String,
        val country: String,
        @field:JsonSerialize(using = ToStringSerializer::class)
        @param:JsonDeserialize(using = LongFromStringReader::class)
        val no: Long,
    ) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(
                @JsonProperty("id") id: String,
                @JsonProperty("country") country: String,
                @JsonProperty("no") @JsonDeserialize(using = LongFromStringReader::class) no: Long,
            ): OwnerCreatorOrder {
                require(country.length == 2) { "need ISO-2" }
                return OwnerCreatorOrder(id, country, no)
            }
        }
    }

    class SafeBadgeWriter : ValueSerializer<SafeBadge>() {
        override fun serialize(value: SafeBadge, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNumber(value.rank)
        }
    }

    class SafeBadgeReader : ValueDeserializer<SafeBadge>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): SafeBadge = SafeBadge(p.intValue)
    }

    @JsonSerialize(using = SafeBadgeWriter::class)
    data class SafeBadge(val rank: Int)

    class AnySetterWithSiblingCountry(val id: String, val country: StrictCountry) {
        private val extras = LinkedHashMap<String, SafeBadge>()

        @JsonAnyGetter
        fun all(): Map<String, SafeBadge> = extras

        @JsonAnySetter
        @JsonDeserialize(contentUsing = SafeBadgeReader::class)
        fun put(name: String, badge: SafeBadge) {
            extras[name] = badge
        }
    }

    class CurrencyKeyReader : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any {
            Currency.getInstance(key)
            return key
        }
    }

    class CurrencyKeyMapState(
        val id: String,
        @param:JsonDeserialize(keyUsing = CurrencyKeyReader::class)
        val rates: Map<String, BigDecimal>,
    )

    @Test
    fun `F18 warns on pathless StreamReadException sibling, validating owner creator, any-setter sibling, and keyUsing map`() {
        val rawWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${OrderWithRawSibling::class.java.name}#amount" to """{"type":"number"}""",
                "${OrderWithRawSibling::class.java.name}#no" to stringSchema,
            ),
            WrittenModels(),
            rawWarnings::add,
        ).complete(stateFragment(OrderWithRawSibling::class.java))
        rawWarnings.any { "${OrderWithRawSibling::class.java.name}#no" in it }.assert().isTrue()

        val creatorWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${OwnerCreatorOrder::class.java.name}#no" to stringSchema),
            WrittenModels(),
            creatorWarnings::add,
        ).complete(stateFragment(OwnerCreatorOrder::class.java))
        creatorWarnings.any { "${OwnerCreatorOrder::class.java.name}#no" in it }.assert().isTrue()

        val anyWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                StrictCountry::class.java.name to stringSchema,
                SafeBadge::class.java.name to """{"type":"integer","format":"int32"}""",
            ),
            WrittenModels(),
            anyWarnings::add,
        ).complete(stateFragment(AnySetterWithSiblingCountry::class.java))
        anyWarnings.any { AnySetterWithSiblingCountry::class.java.name in it }.assert().isTrue()

        val keyWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${CurrencyKeyMapState::class.java.name}#rates" to objectSchema),
            WrittenModels(),
            keyWarnings::add,
        ).complete(stateFragment(CurrencyKeyMapState::class.java))
        keyWarnings.any { "${CurrencyKeyMapState::class.java.name}#rates" in it }.assert().isTrue()
    }

    // --- F19 (Round 4): converter-read subtype with @JsonTypeInfo & container contentUsing reportInputMismatch ---
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(JsonSubTypes.Type(TypedPayment.Card::class, name = "card"))
    sealed interface TypedPayment {
        @JsonSerialize(using = TypedCardWriter::class)
        @JsonDeserialize(converter = TextToCard::class)
        data class Card(val code: String) : TypedPayment
    }

    class TypedCardWriter : ValueSerializer<TypedPayment.Card>() {
        override fun serialize(value: TypedPayment.Card, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.code)
        }

        override fun serializeWithType(
            value: TypedPayment.Card,
            gen: JsonGenerator,
            ctxt: SerializationContext,
            typeSer: tools.jackson.databind.jsontype.TypeSerializer,
        ) {
            val typeId = typeSer.typeId(value, tools.jackson.core.JsonToken.VALUE_STRING)
            val id = typeSer.writeTypePrefix(gen, ctxt, typeId)
            serialize(value, gen, ctxt)
            typeSer.writeTypeSuffix(gen, ctxt, id)
        }
    }

    class TextToCard : StdConverter<String, TypedPayment.Card>() {
        override fun convert(value: String): TypedPayment.Card {
            require(value.length == 2) { "need ISO-2" }
            return TypedPayment.Card(value)
        }
    }

    class TypedPaymentState(val id: String, val payment: TypedPayment)

    class MismatchElementWriter : ValueSerializer<MismatchElement>() {
        override fun serialize(value: MismatchElement, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.raw)
        }
    }

    class MismatchElementReader : ValueDeserializer<MismatchElement>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): MismatchElement {
            val raw = p.string
            if (!raw.startsWith("ACME-")) {
                ctxt.reportInputMismatch<MismatchElement>(MismatchElement::class.java, "need ACME-")
            }
            return MismatchElement(raw)
        }
    }

    @JsonSerialize(using = MismatchElementWriter::class)
    data class MismatchElement(val raw: String)

    class MismatchListState(
        val id: String,
        @param:JsonDeserialize(contentUsing = MismatchElementReader::class)
        val items: List<MismatchElement>,
    )

    class MismatchOptionalState(
        val id: String,
        @param:JsonDeserialize(contentUsing = MismatchElementReader::class)
        val item: Optional<MismatchElement>,
    )

    @Test
    fun `F19 retries converter-read polymorphic subtype cleanly and warns on container element reportInputMismatch`() {
        val polyWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(TypedPayment.Card::class.java.name to stringSchema),
            WrittenModels(),
            polyWarnings::add,
        ).complete(stateFragment(TypedPaymentState::class.java))
        polyWarnings.assert().isEmpty()

        val listWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(MismatchElement::class.java.name to stringSchema),
            WrittenModels(),
            listWarnings::add,
        ).complete(stateFragment(MismatchListState::class.java))
        listWarnings.any { "${MismatchListState::class.java.name}#items" in it }.assert().isTrue()

        val optWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(MismatchElement::class.java.name to stringSchema),
            WrittenModels(),
            optWarnings::add,
        ).complete(stateFragment(MismatchOptionalState::class.java))
        optWarnings.any { "${MismatchOptionalState::class.java.name}#item" in it }.assert().isTrue()
    }

    // --- F23 + coverage: private-field @JsonAnyGetter/@JsonAnySetter with enum entry, unbuilt/omitted any-entry, Java classes ---
    enum class BadgeKind { GOLD, SILVER }

    class BadgeKindWriter : ValueSerializer<BadgeKind>() {
        override fun serialize(value: BadgeKind, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.name.lowercase())
        }
    }

    class BadgeKindReader : ValueDeserializer<BadgeKind>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): BadgeKind =
            BadgeKind.valueOf(p.string.uppercase())
    }

    @JsonSerialize(using = FieldAnyEnumWriter::class)
    enum class FieldAnyEnum { GOLD, SILVER }

    class FieldAnyEnumWriter : ValueSerializer<FieldAnyEnum>() {
        override fun serialize(value: FieldAnyEnum, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.name.lowercase())
        }
    }

    class FieldAnyEnumReader : ValueDeserializer<FieldAnyEnum>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): FieldAnyEnum =
            FieldAnyEnum.valueOf(p.string.uppercase())
    }

    class PrivateFieldAnyMapState(val id: String = "i") {
        @field:JsonAnyGetter
        @field:JsonAnySetter
        @field:JsonDeserialize(contentUsing = FieldAnyEnumReader::class)
        private val extra: MutableMap<String, FieldAnyEnum> = LinkedHashMap()
    }

    interface UnbuiltAnyEntry

    class UnbuiltAnyEntryReader : ValueDeserializer<UnbuiltAnyEntry>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UnbuiltAnyEntry = error("unused")
    }

    class UnbuiltAnySetterState(val id: String = "i") {
        private val extra = LinkedHashMap<String, UnbuiltAnyEntry>()

        @JsonAnyGetter
        fun all(): Map<String, UnbuiltAnyEntry> = extra

        @JsonAnySetter
        @JsonDeserialize(contentUsing = UnbuiltAnyEntryReader::class)
        fun put(name: String, entry: UnbuiltAnyEntry) {
            extra[name] = entry
        }
    }

    class OmittingAnySetterState(val id: String = "i") {
        @JsonAnyGetter
        fun all(): Map<String, SafeBadge> = emptyMap()

        @JsonAnySetter
        @JsonDeserialize(contentUsing = SafeBadgeReader::class)
        fun put(@Suppress("UNUSED_PARAMETER") name: String, @Suppress("UNUSED_PARAMETER") badge: SafeBadge) = Unit
    }

    class RefDiscreteEnumState(
        val id: String,
        @param:JsonSerialize(contentUsing = BadgeKindWriter::class)
        @param:JsonDeserialize(contentUsing = BadgeKindReader::class)
        val opt: Optional<BadgeKind>,
        @param:JsonSerialize(contentUsing = BadgeKindWriter::class)
        @param:JsonDeserialize(contentUsing = BadgeKindReader::class)
        val ref: AtomicReference<BadgeKind>,
    )

    class LossyJavaClassState(val id: String, val money: JavaDeclaredRecord.LossyJavaClass)

    @Test
    fun `F23 reads private-field any-getter cleanly and exercises Java non-record owners and any-setter edge cases`() {
        val fieldWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(FieldAnyEnum::class.java.name to stringSchema),
            WrittenModels(),
            fieldWarnings::add,
        ).complete(stateFragment(PrivateFieldAnyMapState::class.java))
        fieldWarnings.assert().isEmpty()

        val unbuiltWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(UnbuiltAnyEntry::class.java.name to objectSchema),
            WrittenModels(),
            unbuiltWarnings::add,
        ).complete(stateFragment(UnbuiltAnySetterState::class.java))
        unbuiltWarnings.any { UnbuiltAnySetterState::class.java.name in it }.assert().isTrue()

        val omittedWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(SafeBadge::class.java.name to """{"type":"integer","format":"int32"}"""),
            WrittenModels(),
            omittedWarnings::add,
        ).complete(stateFragment(OmittingAnySetterState::class.java))
        omittedWarnings.any { OmittingAnySetterState::class.java.name in it }.assert().isTrue()

        val refWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${RefDiscreteEnumState::class.java.name}#opt" to stringSchema,
                "${RefDiscreteEnumState::class.java.name}#ref" to stringSchema,
            ),
            WrittenModels(),
            refWarnings::add,
        ).complete(stateFragment(RefDiscreteEnumState::class.java))
        refWarnings.assert().isEmpty()

        assertThrows<IllegalStateException>("FinalEnumHolder") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${JavaDeclaredRecord.FinalEnumHolder::class.java.name}#level" to stringSchema),
            ).complete(stateFragment(JavaDeclaredRecord.FinalEnumHolder::class.java))
        }.message.assert().contains("enum constant HIGH", "broken level")

        assertThrows<IllegalStateException>("LossyJavaClass") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(JavaDeclaredRecord.LossyJavaClass::class.java.name to """{"type":"integer","format":"int64"}"""),
            ).complete(stateFragment(LossyJavaClassState::class.java))
        }.message.assert().contains("does not preserve member currency")
    }

    // --- Additional branch coverage for DeclaredTypeFailures / Fidelity / Probe / Variants ---
    @JsonDeserialize(using = PrivatePreservedReader::class)
    class PrivatePreserved private constructor(val code: String) {
        @JsonValue
        fun wire(): String = code

        companion object {
            @JvmStatic
            fun create(code: String): PrivatePreserved = PrivatePreserved(code)
        }
    }

    class PrivatePreservedReader : ValueDeserializer<PrivatePreserved>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PrivatePreserved =
            PrivatePreserved.create(p.string)
    }

    class PrivatePreservedState(val id: String, val item: PrivatePreserved)

    @JsonDeserialize(using = PrivateChangedReader::class)
    class PrivateChanged private constructor(val code: String) {
        @JsonValue
        fun wire(): String = code.uppercase()

        companion object {
            @JvmStatic
            fun create(code: String): PrivateChanged = PrivateChanged(code)
        }
    }

    class PrivateChangedReader : ValueDeserializer<PrivateChanged>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PrivateChanged =
            PrivateChanged.create(p.string)
    }

    class PrivateChangedState(val id: String, val item: PrivateChanged)

    class RangeCode(val from: Int, val to: Int) {
        init {
            require(from == to) { "from must equal to" }
        }

        @JsonValue
        fun wire(): String = "${from.coerceAtLeast(100)}:${to.coerceAtLeast(100)}"

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): RangeCode {
                val (a, b) = raw.split(':')
                return RangeCode(a.toInt(), b.toInt())
            }
        }
    }

    class RangeCodeState(val id: String, val range: RangeCode)

    class ThrowingInstallAnySetterState(val id: String = "i") {
        @JsonAnyGetter
        fun all(): Map<String, SafeBadge> = emptyMap()

        @JsonAnySetter
        @JsonDeserialize(contentUsing = SafeBadgeReader::class)
        fun put(@Suppress("UNUSED_PARAMETER") name: String, @Suppress("UNUSED_PARAMETER") badge: SafeBadge) {
            error("install failed")
        }
    }

    class ThrowingReadBackAnyGetterState(val id: String = "i") {
        private val extras = LinkedHashMap<String, SafeBadge>()

        @JsonAnyGetter
        fun all(): Map<String, SafeBadge> {
            if ("wow_any" in extras && probeCalls++ > 0) error("getter failed on readback")
            return extras
        }

        @JsonAnySetter
        @JsonDeserialize(contentUsing = SafeBadgeReader::class)
        fun put(name: String, badge: SafeBadge) {
            extras[name] = badge
        }

        companion object {
            var probeCalls: Int = 0
        }
    }

    class PathlessNoSyntheticOrder(
        val id: Int,
        @param:JsonSerialize(using = RawIntWriter::class)
        val raw: Int,
        @field:JsonSerialize(using = ToStringSerializer::class)
        @param:JsonDeserialize(using = LongFromStringReader::class)
        val no: Long,
    )

    class RawIntWriter : ValueSerializer<Int>() {
        override fun serialize(value: Int, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeRawValue("badtoken")
        }
    }

    @JsonSerialize(using = ClassLevelElementWriter::class)
    @JsonDeserialize(using = ClassLevelElementReader::class)
    data class ClassLevelElement(val raw: String)

    class ClassLevelElementWriter : ValueSerializer<ClassLevelElement>() {
        override fun serialize(value: ClassLevelElement, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.raw)
        }
    }

    class ClassLevelElementReader : ValueDeserializer<ClassLevelElement>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): ClassLevelElement {
            val v = p.string
            require(v.startsWith("ACME-")) { "need ACME-" }
            return ClassLevelElement(v)
        }
    }

    class RefAndArrayElementState(
        val id: String,
        val opt: Optional<ClassLevelElement>,
        val ref: AtomicReference<ClassLevelElement>,
        val items: Array<ClassLevelElement>,
        val list: List<ClassLevelElement>,
    )

    class ForeignReadValueReader : ValueDeserializer<ForeignReadValue>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): ForeignReadValue {
            val w = ctxt.readValue(p, WirePrice::class.java)
            return ForeignReadValue(w.currency)
        }
    }

    class ForeignReadValueWriter : ValueSerializer<ForeignReadValue>() {
        override fun serialize(value: ForeignReadValue, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.currency)
        }
    }

    @JsonSerialize(using = ForeignReadValueWriter::class)
    @JsonDeserialize(using = ForeignReadValueReader::class)
    data class ForeignReadValue(val currency: String)

    class ForeignReadValueState(val id: String, val item: ForeignReadValue)

    @Test
    fun `private constructors undecided ranges and failing any-setter install or readback warn cleanly`() {
        SchemaIntrospector(javaClass.classLoader, mapOf(PrivatePreserved::class.java.name to stringSchema))
            .complete(stateFragment(PrivatePreservedState::class.java))

        val privateWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(PrivateChanged::class.java.name to stringSchema),
            WrittenModels(),
            privateWarnings::add,
        ).complete(stateFragment(PrivateChangedState::class.java))
        privateWarnings.any { PrivateChanged::class.java.name in it }.assert().isTrue()

        val rangeWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(RangeCode::class.java.name to stringSchema),
            WrittenModels(),
            rangeWarnings::add,
        ).complete(stateFragment(RangeCodeState::class.java))
        rangeWarnings.any { RangeCode::class.java.name in it }.assert().isTrue()

        val installWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(SafeBadge::class.java.name to """{"type":"integer","format":"int32"}"""),
            WrittenModels(),
            installWarnings::add,
        ).complete(stateFragment(ThrowingInstallAnySetterState::class.java))
        installWarnings.any { ThrowingInstallAnySetterState::class.java.name in it }.assert().isTrue()

        ThrowingReadBackAnyGetterState.probeCalls = 0
        val readbackWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(SafeBadge::class.java.name to """{"type":"integer","format":"int32"}"""),
            WrittenModels(),
            readbackWarnings::add,
        ).complete(stateFragment(ThrowingReadBackAnyGetterState::class.java))
        readbackWarnings.any { ThrowingReadBackAnyGetterState::class.java.name in it }.assert().isTrue()
    }

    @Test
    fun `pathless failures without synthetic text container elements and foreign readValue shapes are classified`() {
        assertThrows<IllegalStateException>("PathlessNoSyntheticOrder") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(
                    "${PathlessNoSyntheticOrder::class.java.name}#raw" to """{"type":"integer","format":"int32"}""",
                    "${PathlessNoSyntheticOrder::class.java.name}#no" to stringSchema,
                ),
            ).complete(stateFragment(PathlessNoSyntheticOrder::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        val containerWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${RefAndArrayElementState::class.java.name}#opt" to stringSchema,
                "${RefAndArrayElementState::class.java.name}#ref" to stringSchema,
                "${RefAndArrayElementState::class.java.name}#items" to """{"type":"array","items":{"type":"string"}}""",
                "${RefAndArrayElementState::class.java.name}#list" to """{"type":"array","items":{"type":"string"}}""",
                ClassLevelElement::class.java.name to stringSchema,
            ),
            WrittenModels(),
            containerWarnings::add,
        ).complete(stateFragment(RefAndArrayElementState::class.java))
        containerWarnings.any { "${RefAndArrayElementState::class.java.name}#opt" in it }.assert().isTrue()
        containerWarnings.any { "${RefAndArrayElementState::class.java.name}#ref" in it }.assert().isTrue()
        containerWarnings.any { "${RefAndArrayElementState::class.java.name}#items" in it }.assert().isTrue()
        containerWarnings.any { "${RefAndArrayElementState::class.java.name}#list" in it }.assert().isTrue()
        containerWarnings.any { ClassLevelElement::class.java.name in it }.assert().isTrue()

        assertThrows<IllegalStateException>("ForeignReadValue") {
            SchemaIntrospector(javaClass.classLoader, mapOf(ForeignReadValue::class.java.name to stringSchema))
                .complete(stateFragment(ForeignReadValueState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")
    }

    // --- F24, F25, F26 regressions ---
    class LongValueReader : ValueDeserializer<Long>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Long = p.longValue
    }

    class TextLongCoercionOrder(
        val id: String,
        @field:JsonSerialize(using = ToStringSerializer::class)
        @param:JsonDeserialize(using = LongValueReader::class)
        val no: Long,
    )

    @JsonSerialize(using = SealedContactWriter::class)
    @JsonDeserialize(using = SealedContactReader::class)
    sealed interface SealedContact {
        @JsonDeserialize(using = ValueDeserializer.None::class)
        data class Email(val address: String) : SealedContact
    }

    class SealedContactWriter : ValueSerializer<SealedContact>() {
        override fun serialize(value: SealedContact, gen: JsonGenerator, ctxt: SerializationContext) {
            val email = value as SealedContact.Email
            gen.writeString(email.address)
        }
    }

    class SealedContactReader : ValueDeserializer<SealedContact>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): SealedContact {
            val raw = p.string
            if ('@' !in raw) {
                ctxt.reportInputMismatch<SealedContact>(SealedContact::class.java, "need @ in %s", raw)
            }
            return SealedContact.Email(raw)
        }
    }

    class SealedContactState(val id: String, val contact: SealedContact)

    class AcceptAnyKeyReader : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = key
    }

    class KeyReaderMissingValueMapState(
        val id: String,
        @field:JsonSerialize(contentUsing = ToStringSerializer::class)
        @param:JsonDeserialize(keyUsing = AcceptAnyKeyReader::class)
        val rates: Map<String, Long>,
    )

    @Test
    fun `F24 refuses text-written Long read with p longValue beside String id`() {
        assertThrows<IllegalStateException>("TextLongCoercionOrder") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${TextLongCoercionOrder::class.java.name}#no" to stringSchema),
            ).complete(stateFragment(TextLongCoercionOrder::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")
    }

    @Test
    fun `F24 retries raw-number String property cleanly without warning`() {
        val rawTargetWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${OrderWithRawSibling::class.java.name}#amount" to """{"type":"number"}""",
                "${OrderWithRawSibling::class.java.name}#no" to stringSchema,
            ),
            WrittenModels(),
            rawTargetWarnings::add,
        ).complete(stateFragment(OrderWithRawSibling::class.java))
        rawTargetWarnings.any { "${OrderWithRawSibling::class.java.name}#amount" in it }.assert().isFalse()
    }

    @Test
    fun `F25 recognizes custom reader on sealed base when leaf resets JsonDeserialize None`() {
        val sealedWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(SealedContact::class.java.name to stringSchema),
            WrittenModels(),
            sealedWarnings::add,
        ).complete(stateFragment(SealedContactState::class.java))
        sealedWarnings.any { SealedContact::class.java.name in it }.assert().isTrue()
    }

    @Test
    fun `F26 refuses map with custom key reader and missing content reader`() {
        assertThrows<IllegalStateException>("KeyReaderMissingValueMapState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(
                    "${KeyReaderMissingValueMapState::class.java.name}#rates" to
                        """{"type":"object","additionalProperties":{"type":"string"}}""",
                ),
            ).complete(stateFragment(KeyReaderMissingValueMapState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")
    }
}
