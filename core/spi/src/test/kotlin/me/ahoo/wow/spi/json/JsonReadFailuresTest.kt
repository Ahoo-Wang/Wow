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

package me.ahoo.wow.spi.json

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.json.JsonReadFailure.Reason
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.exc.StreamConstraintsException
import tools.jackson.core.exc.StreamReadException
import tools.jackson.core.util.JsonParserDelegate
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.json.JsonMapper
import java.io.DataInput
import java.io.DataInputStream
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant

/**
 * Where a refusal is and why ([JsonReadFailures]): the path, the code and the kind given, always; the kind expected
 * only for a scalar class Wow's JSON describes or an enumeration, never for a class whose form is its own.
 */
class JsonReadFailuresTest {
    private val failures = JsonReadFailures(WowJson.mapper)

    data class Item(val sku: String, val quantity: Int)

    data class Order(val items: List<Item>, val tags: Map<String, Int> = emptyMap(), val at: Instant? = null)

    /** Written as its amount, read from a value of its own. */
    class Money(@get:JsonValue val amount: String)

    class Sku
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(val value: Map<String, String>)

    @JvmInline
    value class Code(val value: String)

    /** Read by a reader of its own, from text alone. */
    @JsonDeserialize(using = Badge.Reader::class)
    class Badge(val text: String) {
        class Reader : ValueDeserializer<Badge>() {
            override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Badge =
                if (p.currentToken() == JsonToken.VALUE_STRING) {
                    Badge(p.string)
                } else {
                    ctxt.handleUnexpectedToken(Badge::class.java, p) as Badge
                }
        }
    }

    data class Shelf(
        val anything: Any,
        val pair: Pair<String, Int>? = null,
        val money: Money? = null,
        val sku: Sku? = null,
        val code: Code? = null,
        val badge: Badge? = null,
        val ints: IntArray? = null,
        val counts: Map<String, Int> = emptyMap(),
        val item: Item? = null,
    )

    private inline fun <reified T> failureOf(json: String): JsonReadFailure {
        val failure = runCatching { WowJson.mapper.readValue(json, T::class.java) }.exceptionOrNull()
        return failures.of(WowJson.mapper.readTree(json), T::class.java, failure as JacksonException)!!
    }

    @Test
    fun `a refusal should name the property by its path in the JSON`() {
        failureOf<Order>("""{"items":[{"sku":"a","quantity":1.5}]}""").run {
            path.assert().isEqualTo("items[0].quantity")
            message.assert().isEqualTo("Expected an integer, given a number.")
        }
        failureOf<Order>("""{"items":[{"sku":"a","quantity":1},{"sku":"b","quantity":3000000000}]}""").run {
            path.assert().isEqualTo("items[1].quantity")
            reason.assert().isEqualTo(Reason.OUT_OF_RANGE)
        }
        failureOf<Order>("""{"items":[],"tags":{"a":"x"}}""").run {
            path.assert().isEqualTo("tags.a")
            message.assert().isEqualTo("Expected an integer, given a string.")
        }
        failureOf<Order>("""{"items":[],"at":[2026]}""").run {
            path.assert().isEqualTo("at")
            message.assert().isEqualTo("Expected a string, given an array.")
        }
    }

    @Test
    fun `a property left out or null should be required, with no type claimed`() {
        failureOf<Order>("""{"items":[{"quantity":1}]}""").run {
            path.assert().isEqualTo("items[0].sku")
            reason.assert().isEqualTo(Reason.WRONG_KIND)
            message.assert().isEqualTo("A value is required, given none.")
        }
        failureOf<Order>("""{"items":[{"sku":null,"quantity":1}]}""").message.assert()
            .isEqualTo("A value is required, given null.")
        failureOf<Shelf>("{}").run {
            path.assert().isEqualTo("anything")
            message.assert().isEqualTo("A value is required, given none.")
        }
    }

    @Test
    fun `a class that is no scalar of Wow's JSON should be given the kind given alone`() {
        mapOf(
            """{"items":{}}""" to ("items" to "an object"),
            "[1]" to ("" to "an array"),
        ).forEach { (json, expected) ->
            failureOf<Order>(json).run {
                path.assert().describedAs(json).isEqualTo(expected.first)
                reason.assert().describedAs(json).isEqualTo(Reason.INVALID_FORMAT)
                message.assert().describedAs(json).isEqualTo("Not a valid value of its type, given ${expected.second}.")
            }
        }
        // A value class, one written by @JsonValue, one read by a reader of its own, a platform class and a container:
        // none is taken for an object.
        mapOf(
            "pair" to "[1]",
            "money" to "[1]",
            "sku" to "[1]",
            "badge" to "1",
            "ints" to "{}",
            "counts" to "[]",
            "item" to "\"x\"",
        ).forEach { (property, value) ->
            failureOf<Shelf>("""{"anything":1,"$property":$value}""").run {
                path.assert().describedAs(property).isEqualTo(property)
                reason.assert().describedAs(property).isEqualTo(Reason.INVALID_FORMAT)
                message.assert().describedAs(property).startsWith("Not a valid value of its type, given ")
            }
        }
        // A value class over text reads as its text: a number for it is a number for a String.
        failureOf<Shelf>("""{"anything":1,"code":5}""").run {
            path.assert().isEqualTo("code")
            message.assert().isEqualTo("Expected a string, given an integer.")
        }
    }

    @Test
    fun `a failure that is not about a value should be described as none`() {
        val syntax = runCatching { WowJson.mapper.readTree("{not json") }.exceptionOrNull() as JacksonException
        failures.of(WowJson.mapper.readTree("{}"), Order::class.java, syntax).assert().isNull()
    }

    @Test
    fun `a property given twice should be found by its path, and none in JSON that gives none`() {
        fun duplicate(json: String) = failures.duplicateIn(json.toByteArray())
        duplicate("""{"sku":"a","sku":"b"}""")!!.run {
            path.assert().isEqualTo("sku")
            reason.assert().isEqualTo(Reason.DUPLICATE_PROPERTY)
            message.assert().isEqualTo("Given more than once in its object.")
        }
        duplicate("""{"items":[{"sku":"a"},{"sku":"b","quantity":1,"sku":"c"}]}""")!!.path.assert()
            .isEqualTo("items[1].sku")
        duplicate("""{"tags":{"a":1,"a":2}}""")!!.path.assert().isEqualTo("tags.a")
        duplicate("""{"items":[{"sku":"a"},{"sku":"a"}]}""").assert().isNull()
        duplicate("""{"sku":"a",""").assert().isNull()
    }

    @Test
    fun `the request reader should refuse a property given twice`() {
        val reader = failures.requestReader.forType(Item::class.java)
        assertThrows<JacksonException> { reader.readValue<Item>("""{"sku":"a","sku":"b","quantity":1}""") }
        WowJson.mapper.readValue("""{"sku":"a","sku":"b","quantity":1}""", Item::class.java).sku.assert().isEqualTo("b")
    }

    data class Priced(val price: Int, val quantity: Int) {
        val total: Int get() = price * quantity
        val isFree: Boolean get() = price == 0
        var note: String = ""
    }

    /**
     * A getter alone whose value a creator's parameter of its name gives is a property read, not a computed one; a
     * creator's parameter with no getter (`offset`) is read too.
     */
    class Celsius(degrees: Double, offset: Double = 0.0) {
        private val value = degrees + offset
        val degrees: Double get() = value
    }

    @Test
    fun `a reader refusing an unknown property should name it, and read what Wow writes of a computed one`() {
        val reader = failures.requestReader.forType(Priced::class.java)
            .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        val text = WowJson.mapper.writeValueAsString(Priced(2, 3))
        val written = WowJson.mapper.readTree(text).propertyNames()
        written.assert().containsExactlyInAnyOrder("price", "quantity", "total", "isFree", "note")
        reader.readValue<Priced>(text).assert().isEqualTo(Priced(2, 3))
        reader.readValue<Priced>("""{"price":2,"quantity":3,"total":99,"note":"gift"}""").run {
            total.assert().isEqualTo(6)
            note.assert().isEqualTo("gift")
        }
        failures.requestReader.forType(Celsius::class.java).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .readValue<Celsius>("""{"degrees":21.0,"offset":0.5}""").degrees.assert().isEqualTo(21.5)
        val json = """{"price":2,"quantity":3,"Quantity":5}"""
        val failure = assertThrows<JacksonException> { reader.readValue<Priced>(json) }
        failures.of(WowJson.mapper.readTree(json), Priced::class.java, failure)!!.run {
            path.assert().isEqualTo("Quantity")
            reason.assert().isEqualTo(Reason.UNKNOWN_PROPERTY)
            message.assert().isEqualTo("Not a property of its type.")
        }
    }

    /** Gives `note` up for the stored events that hold it, and `total`, which it computes now. */
    @JsonIgnoreProperties(value = ["note", "total"], allowGetters = true)
    data class GivingUp(val price: Int) {
        val total: Int get() = price
    }

    @Test
    fun `a name a class gives up should be one it does not have to a request alone, a computed one known`() {
        val json = """{"price":2,"note":"gift"}"""
        val reader = failures.requestReader.forType(GivingUp::class.java)
            .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        val failure = assertThrows<JacksonException> { reader.readValue<GivingUp>(json) }
        failures.of(WowJson.mapper.readTree(json), GivingUp::class.java, failure)!!.run {
            path.assert().isEqualTo("note")
            reason.assert().isEqualTo(Reason.UNKNOWN_PROPERTY)
        }
        reader.readValue<GivingUp>("""{"price":2,"total":9}""").assert().isEqualTo(GivingUp(2))
        WowJson.mapper.readerFor(GivingUp::class.java).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .readValue<GivingUp>(json).assert().isEqualTo(GivingUp(2))
    }

    @JsonIgnoreProperties("role", "tenantId")
    data class AnyGivingUp(
        val sku: String,
        @param:JsonAnySetter @get:JsonAnyGetter val more: Map<String, Any?> = emptyMap(),
    )

    @JsonIgnoreProperties("role")
    class AnySetterGivingUp(val sku: String) {
        private val more = mutableMapOf<String, Any?>()

        @JsonAnySetter
        fun put(name: String, value: Any?) = more.set(name, value)
    }

    @JsonIgnoreProperties("note")
    data class AliasGivingUp(val sku: String, @JsonAlias("note") val remark: String = "")

    data class Payment(val status: String = "", val amount: Int = 0)

    @JsonIgnoreProperties("status", "note")
    data class UnwrappingGivingUp(val sku: String, @get:JsonUnwrapped val pay: Payment)

    @JsonIgnoreProperties("note")
    data class PaymentGivingUp(val status: String = "")
    data class UnwrappingGivenUp(val sku: String, @get:JsonUnwrapped(prefix = "pay_") val pay: PaymentGivingUp)

    data class Holding(@field:JsonIgnoreProperties("extra") val held: GivingUp)

    data class HoldingAnyCase(
        @field:JsonFormat(with = [JsonFormat.Feature.ACCEPT_CASE_INSENSITIVE_PROPERTIES]) val held: GivingUp,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind", visible = true)
    @JsonIgnoreProperties("kind", "note")
    sealed interface Told {
        @JsonTypeName("card")
        data class Card(val number: String) : Told
    }

    data class HoldingTold(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind", visible = true) val pay: ToldByHolder,
    )

    @JsonTypeName("card")
    @JsonIgnoreProperties("kind", "note")
    data class ToldByHolder(val number: String)

    @JsonIgnoreProperties("note")
    interface NoteGivenUp

    data class InheritedGivingUp(val sku: String, @JsonAlias("note") val remark: String = "") : NoteGivenUp

    private fun strict(type: Class<*>) =
        failures.requestReader.forType(type).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    @TestFactory
    fun `a name a class gives up should be refused, not read into what else would take it`(): List<DynamicTest> = listOf(
        Triple(AnyGivingUp::class.java, """{"sku":"a","role":"admin","color":"red"}""", "role"),
        Triple(AnySetterGivingUp::class.java, """{"sku":"a","role":"admin"}""", "role"),
        Triple(AliasGivingUp::class.java, """{"sku":"a","note":"n"}""", "note"),
        Triple(UnwrappingGivingUp::class.java, """{"sku":"a","amount":1,"note":"n"}""", "note"),
        Triple(UnwrappingGivenUp::class.java, """{"sku":"a","pay_status":"paid","note":"n"}""", "note"),
        Triple(Holding::class.java, """{"held":{"price":2,"note":"n"}}""", "held.note"),
        Triple(HoldingAnyCase::class.java, """{"held":{"price":2,"note":"n"}}""", "held.note"),
        Triple(Told::class.java, """{"kind":"card","number":"1","note":"n"}""", "note"),
        Triple(HoldingTold::class.java, """{"pay":{"kind":"card","number":"1","note":"n"}}""", "pay.note"),
        Triple(InheritedGivingUp::class.java, """{"sku":"a","note":"n"}""", "note"),
    ).map { (type, json, path) ->
        dynamicTest(type.simpleName) {
            val failure = assertThrows<JacksonException> { strict(type).readValue<Any>(json) }
            failures.of(WowJson.mapper.readTree(json), type, failure)!!.run {
                this.path.assert().isEqualTo(path)
                reason.assert().isEqualTo(Reason.UNKNOWN_PROPERTY)
            }
        }
    }

    @TestFactory
    fun `a name a class lists should be read as Wow's JSON reads it where a member of the class or its type has it`() =
        listOf(
            UnwrappingGivingUp::class.java to """{"sku":"a","status":"paid","amount":1}""",
            UnwrappingGivenUp::class.java to """{"sku":"a","pay_status":"paid"}""",
            Told::class.java to """{"kind":"card","number":"1"}""",
            HoldingTold::class.java to """{"pay":{"kind":"card","number":"1"}}""",
            AnyGivingUp::class.java to """{"sku":"a","color":"red"}""",
            Holding::class.java to """{"held":{"price":2,"extra":1}}""",
        ).map { (type, json) ->
            dynamicTest(type.simpleName) {
                strict(type).readValue<Any>(json).assert().isEqualTo(WowJson.mapper.readValue(json, type))
            }
        }

    data class Amount(val value: BigDecimal)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface QuotedAmount {
        @JsonTypeName("amount")
        data class Fixed(val value: BigDecimal) : QuotedAmount
    }

    data class UnwrappedAmount(val sku: String, @get:JsonUnwrapped val amount: Amount)

    @Test
    fun `internal mappers should read stored wide numbers while the request reader keeps the 1000-digit limit`() {
        val digits1000 = "1" + "0".repeat(999)
        val digits1001 = "1" + "0".repeat(1000)
        val wideDecimal = "-" + "9".repeat(131_072) + "." + "9".repeat(16_383)
        val wideInteger = "1" + "0".repeat(2000)

        // Internal mappers read numbers up to the widest stored exact decimal (131,072 integer + 16,383 fractional).
        WowJson.mapper.readValue("""{"value":$digits1001}""", Amount::class.java).value.assert()
            .isEqualTo(BigDecimal(digits1001))
        WowJson.mapper.readValue("""{"value":$wideDecimal}""", Amount::class.java).value.assert()
            .isEqualTo(BigDecimal(wideDecimal))
        WowJson.mapper.readTree("""{"count":$wideInteger}""")["count"].bigIntegerValue().assert()
            .isEqualTo(BigInteger(wideInteger))
        WowJson.reader.readValue("""{"value":$digits1001}""", Amount::class.java).value.assert()
            .isEqualTo(BigDecimal(digits1001))

        // External request bodies stay bound by Jackson's default 1,000-digit limit.
        val reader = failures.requestReader.forType(Amount::class.java)
        reader.readValue<Amount>("""{"value":$digits1000}""").value.assert().isEqualTo(BigDecimal(digits1000))
        failures.readRequestTree("""{"value":$digits1000}""".toByteArray()).assert().isNotNull()
        assertThrows<StreamConstraintsException> { reader.readValue<Amount>("""{"value":$digits1001}""") }
        assertThrows<StreamConstraintsException> { failures.requestReader.readTree("""{"value":$digits1001}""") }
        failures.readRequestTree("""{"value":$digits1001}""".toByteArray()).assert().isNull()
        // duplicateIn must not throw when a request body exceeds the 1,000-digit constraint.
        failures.duplicateIn("""{"value":$digits1001}""".toByteArray()).assert().isNull()

        // Custom mappers built from WowJson.builder() keep their configuration and still enforce 1,000 digits on requests.
        val custom = WowJson.builder().build()
        val customFailures = JsonReadFailures(custom)
        custom.readTree("""{"value":$digits1001}""")["value"].bigIntegerValue().assert()
            .isEqualTo(BigInteger(digits1001))
        assertThrows<StreamConstraintsException> { customFailures.requestReader.readTree("""{"value":$digits1001}""") }
        customFailures.duplicateIn("""{"value":$digits1001}""".toByteArray()).assert().isNull()

        // A mapper already capped at or below Jackson's default 1,000-digit limit is reused as-is.
        val alreadyCapped = WowJson.withRequestReadConstraints(WowJson.mapper)
        WowJson.withRequestReadConstraints(alreadyCapped).assert().isSameAs(alreadyCapped)
        assertThrows<StreamConstraintsException> {
            JsonReadFailures(alreadyCapped).requestReader.readTree("""{"value":$digits1001}""")
        }
    }

    @Test
    fun `exponent exceeding Int MAX_VALUE fails as StreamReadException rather than leaking NumberFormatException`() {
        val plainFailures = JsonReadFailures(
            JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build(),
        )
        listOf(
            """{"value":1e2147483648}""",
            """{"value":-1e2147483648}""",
            """{"value":1e-2147483648}""",
            """{"value":1e999999999999}""",
        ).forEach { json ->
            val bytes = json.toByteArray()
            assertThrows<StreamReadException>(json) { failures.requestReader.readTree(bytes) }
            assertThrows<StreamReadException>(json) {
                failures.requestReader.forType(Amount::class.java).readValue<Amount>(bytes)
            }
            assertThrows<StreamReadException>(json) {
                failures.requestReader.forType(Map::class.java).readValue<Map<*, *>>(bytes)
            }
            assertThrows<StreamReadException>(json) { plainFailures.requestReader.readTree(bytes) }
            failures.readRequestTree(bytes).assert().describedAs(json).isNull()
            failures.duplicateIn(bytes).assert().describedAs(json).isNull()
        }
        // Buffered replay (@JsonTypeInfo with type property after the number, and @JsonUnwrapped) must also fail as
        // JacksonException rather than leaking raw NumberFormatException from TokenBuffer.Parser.
        assertThrows<JacksonException> {
            failures.requestReader.forType(QuotedAmount::class.java)
                .readValue<QuotedAmount>("""{"value":1e2147483648,"kind":"amount"}""")
        }
        assertThrows<JacksonException> {
            failures.requestReader.forType(UnwrappedAmount::class.java)
                .readValue<UnwrappedAmount>("""{"sku":"a","value":1e2147483648}""")
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(CustomDecimalAmount::class, name = "decimal"),
        JsonSubTypes.Type(BuggyStringAmount::class, name = "buggy"),
    )
    sealed interface CustomPoly

    @JsonDeserialize(using = CustomDecimalAmountDeserializer::class)
    data class CustomDecimalAmount(val value: BigDecimal) : CustomPoly

    @JsonDeserialize(using = BuggyStringAmountDeserializer::class)
    data class BuggyStringAmount(val value: Int) : CustomPoly

    class CustomDecimalAmountDeserializer : ValueDeserializer<CustomDecimalAmount>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomDecimalAmount {
            var value = BigDecimal.ZERO
            var token = if (p.currentToken() == JsonToken.START_OBJECT) p.nextToken() else p.currentToken()
            while (token != null && token != JsonToken.END_OBJECT) {
                val field = p.currentName()
                p.nextToken()
                if (field == "value") value = p.decimalValue else p.skipChildren()
                token = p.nextToken()
            }
            return CustomDecimalAmount(value)
        }
    }

    class BuggyStringAmountDeserializer : ValueDeserializer<BuggyStringAmount>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): BuggyStringAmount {
            var value = 0
            var token = if (p.currentToken() == JsonToken.START_OBJECT) p.nextToken() else p.currentToken()
            while (token != null && token != JsonToken.END_OBJECT) {
                val field = p.currentName()
                p.nextToken()
                if (field == "value") value = p.string.toInt() else p.skipChildren()
                token = p.nextToken()
            }
            return BuggyStringAmount(value)
        }
    }

    @Test
    fun `readRequest turns TokenBuffer NumberFormatException into StreamReadException without masking user bugs`() {
        val plainFailures = JsonReadFailures(JsonMapper.builder().build())
        val bad = """{"value":1e2147483648,"kind":"decimal"}""".toByteArray()
        val error = assertThrows<StreamReadException> {
            failures.readRequest<CustomPoly>(failures.requestReader.forType(CustomPoly::class.java), bad)
        }
        error.suppressed.single().assert().isInstanceOf(NumberFormatException::class.java)
        assertThrows<StreamReadException> {
            plainFailures.readRequest<CustomPoly>(plainFailures.requestReader.forType(CustomPoly::class.java), bad)
        }
        val good = """{"value":12.5,"kind":"decimal"}""".toByteArray()
        failures.readRequest<CustomPoly>(failures.requestReader.forType(CustomPoly::class.java), good)
            .assert().isEqualTo(CustomDecimalAmount(BigDecimal("12.5")))
        val buggy = """{"value":"abc","kind":"buggy"}""".toByteArray()
        assertThrows<NumberFormatException> {
            failures.readRequest<CustomPoly>(failures.requestReader.forType(CustomPoly::class.java), buggy)
        }
    }

    @Test
    fun `SafeNumberJsonFactory and SafeNumberParser wrap every parser source and number read`() {
        val factory = WowJson.withRequestReadConstraints(WowJson.mapper).tokenStreamFactory() as SafeNumberJsonFactory
        factory.copy().assert().isInstanceOf(SafeNumberJsonFactory::class.java)
        factory.snapshot().assert().isSameAs(factory)
        val payload = """{"value":1}"""
        val bytes = payload.toByteArray()
        val reader = failures.requestReader
        reader.createParser(bytes).use { it.assert().isInstanceOf(SafeNumberParser::class.java) }
        reader.createParser(bytes.inputStream()).use { it.assert().isInstanceOf(SafeNumberParser::class.java) }
        reader.createParser(payload.reader()).use { it.assert().isInstanceOf(SafeNumberParser::class.java) }
        reader.createParser(payload.toCharArray()).use { it.assert().isInstanceOf(SafeNumberParser::class.java) }
        reader.createParser(DataInputStream(bytes.inputStream()) as DataInput)
            .use { it.assert().isInstanceOf(SafeNumberParser::class.java) }

        reader.createParser("1").use { parser ->
            parser.nextToken()
            numberReads(parser).forEach { read -> read().assert().isNotNull() }
        }

        val boom = NumberFormatException("exponent overflow")
        val backing = WowJson.mapper.createParser(bytes)
        backing.use { raw ->
            val wrapped = SafeNumberParser(FailingNumberParser(raw, boom))
            numberReads(wrapped).forEach { call ->
                val error = assertThrows<StreamReadException> { call() }
                error.cause.assert().isSameAs(boom)
                error.originalMessage.assert().isEqualTo("Malformed numeric value")
            }
        }
    }

    private fun numberReads(parser: JsonParser): List<() -> Any?> = listOf(
        { parser.decimalValue },
        { parser.numberValue },
        { parser.numberValueExact },
        { parser.numberValueDeferred },
        { parser.numberType },
        { parser.bigIntegerValue },
        { parser.doubleValue },
        { parser.floatValue },
        { parser.intValue },
        { parser.longValue },
        { parser.shortValue },
        { parser.byteValue },
        { parser.valueAsInt },
        { parser.getValueAsInt(0) },
        { parser.valueAsLong },
        { parser.getValueAsLong(0L) },
        { parser.valueAsDouble },
        { parser.getValueAsDouble(0.0) },
    )

    private class FailingNumberParser(delegate: JsonParser, private val failure: NumberFormatException) :
        JsonParserDelegate(delegate) {
        override fun getDecimalValue(): BigDecimal = throw failure
        override fun getNumberValue(): Number = throw failure
        override fun getNumberValueExact(): Number = throw failure
        override fun getNumberValueDeferred(): Any = throw failure
        override fun getNumberType(): NumberType = throw failure
        override fun getBigIntegerValue(): BigInteger = throw failure
        override fun getDoubleValue(): Double = throw failure
        override fun getFloatValue(): Float = throw failure
        override fun getIntValue(): Int = throw failure
        override fun getLongValue(): Long = throw failure
        override fun getShortValue(): Short = throw failure
        override fun getByteValue(): Byte = throw failure
        override fun getValueAsInt(): Int = throw failure
        override fun getValueAsInt(defaultValue: Int): Int = throw failure
        override fun getValueAsLong(): Long = throw failure
        override fun getValueAsLong(defaultValue: Long): Long = throw failure
        override fun getValueAsDouble(): Double = throw failure
        override fun getValueAsDouble(defaultValue: Double): Double = throw failure
    }
}
