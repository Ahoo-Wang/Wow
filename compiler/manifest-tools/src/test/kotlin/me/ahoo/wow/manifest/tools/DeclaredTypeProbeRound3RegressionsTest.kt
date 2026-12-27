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
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer
import tools.jackson.databind.util.StdConverter
import java.math.BigDecimal
import java.util.Currency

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
        twoPropsWarnings.assert().isNotEmpty()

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
}
