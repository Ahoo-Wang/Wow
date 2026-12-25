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

package me.ahoo.wow.mongo

import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.query.MongoSnapshotDocuments
import me.ahoo.wow.spi.json.WowJson
import org.bson.BsonDocument
import org.bson.Document
import org.bson.RawBsonDocument
import org.bson.codecs.BsonDocumentCodec
import org.bson.codecs.DocumentCodec
import org.bson.types.Decimal128
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.core.JacksonException
import java.math.BigDecimal
import java.math.BigInteger

class ExactBsonTest {
    /** The bytes the driver writes for [document]. */
    private fun bytesOf(document: BsonDocument) = RawBsonDocument(document, BsonDocumentCodec()).byteBuffer.array()

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{}""",
            """{"a":1,"b":"x","c":true,"d":false,"e":null}""",
            """{"nested":{"list":[1,[2,3],{"k":"v"},[],{}],"empty":{}}}""",
            """{"int":2147483647,"long":2147483648,"negative":-9223372036854775808}""",
            """{"big":123456789012345678901234567890,"bigNegative":-99999999999999999999}""",
            """{"scale":2.50,"zero":0.0,"exponent":1e3,"small":-1.5E-7,"digits":1.234567890123456789012345678901234}""",
            """{"unicode":"é中文\uD83D\uDE00","escaped":"a\"b\\c\n"}""",
            """{"twice":1,"other":2,"twice":3}""",
            """{"ref":{"${'$'}ref":"x","${'$'}id":1}}""",
            """{"${'$'}ref":"x","${'$'}id":1,"${'$'}db":"d","extra":2.50}""",
            """{"items":[{"${'$'}ref":"x","${'$'}id":1,"extra":true}]}""",
        ],
    )
    fun `the streamed BSON is the one the tree gives, byte for byte`(text: String) {
        val streamed = ExactBson.bson(text)
        val tree = RawBsonDocument(ExactBson.document(text), DocumentCodec())
        bytesOf(streamed).assert().isEqualTo(tree.byteBuffer.array())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"decimal":1.234567890123456789012345678901234567890}""",
            """{"integer":12345678901234567890123456789012345678}""",
            """{"exponent":1e9999}""",
            """{"a\u0000b":1}""",
            """{"nested":{"a\u0000":1}}""",
            """[1,2]""",
            """"text"""",
            """{"a":1} {"b":2}""",
        ],
    )
    fun `what the tree refuses, the stream refuses`(text: String) {
        val tree = runCatching { ExactBson.document(text) }.exceptionOrNull()
        val streamed = runCatching { ExactBson.bson(text) }.exceptionOrNull()
        tree.assert().describedAs("the tree's refusal of $text").isNotNull()
        streamed.assert().describedAs("the stream's refusal of $text").isNotNull()
        // Both a value refused, or both a malformed document.
        (streamed is IllegalArgumentException).assert().isEqualTo(tree is IllegalArgumentException)
        (streamed is JacksonException).assert().isEqualTo(tree is JacksonException)
    }

    @Test
    fun `exact decimal refusals name the field path, never the numeric value (#8115)`() {
        val longDecimal = "1.234567890123456789012345678901234567890"
        val longInt = "12345678901234567890123456789012345678"
        val hugeExp = "1E+9999"
        val clampedExp = "1E-6177"
        val cases = listOf(
            """{"decimal":$longDecimal}""" to ("Field 'decimal'" to longDecimal),
            """{"nested":{"items":[{"amount":$longInt}]}}""" to ("Field 'nested.items[0].amount'" to longInt),
            """{"nested":{"rate":$hugeExp}}""" to ("Field 'nested.rate'" to "9999"),
            """{"tiny":$clampedExp}""" to ("Field 'tiny'" to "6177"),
        )
        cases.forEach { (json, expected) ->
            val (pathLabel, secret) = expected
            listOf(
                runCatching { ExactBson.document(json) }.exceptionOrNull()!!,
                runCatching { ExactBson.bson(json) }.exceptionOrNull()!!,
            ).forEach { error ->
                error.assert().isInstanceOf(IllegalArgumentException::class.java)
                error.message.assert().contains(pathLabel).doesNotContain(secret)
                val refusal = MongoFailures.refusalOf("the snapshot", error as Exception)!!
                refusal.message.assert().contains(pathLabel).doesNotContain(secret)
            }
        }
        // Empty path default ("A number"):
        val bare = runCatching { ExactBson.decimal128(java.math.BigDecimal(longDecimal)) }.exceptionOrNull()!!
        bare.message.assert().startsWith("A number has ").doesNotContain(longDecimal)
        val bareExp = runCatching { ExactBson.decimal128(java.math.BigDecimal(hugeExp)) }.exceptionOrNull()!!
        bareExp.message.assert().isEqualTo("A number is beyond what MongoDB stores exactly.")
        val bareClamped = runCatching { ExactBson.decimal128(java.math.BigDecimal(clampedExp)) }.exceptionOrNull()!!
        bareClamped.message.assert().isEqualTo("A number is beyond what MongoDB stores exactly.")
    }

    @Test
    fun `node converts a BSON double emitted by MongoDB aggregation stages to JSON`() {
        val node = ExactBson.node(1.5)
        node.isDouble.assert().isTrue()
        node.doubleValue().assert().isEqualTo(1.5)
    }

    @Test
    fun `node converts Decimal128 negative zero forms preserving scale and maps NaN or infinity to null (#9310)`() {
        // V10 writes the smallest Decimal128 exponent (-1E-6176); MongoDB $avg of [-1E-6176, 0] underflows to -0E-6176,
        // and $toDecimal(-0.0) emits -0.0.
        ExactBson.bson("""{"amount":-1E-6176}""").containsKey("amount").assert().isTrue()

        val negativeZeros = listOf(
            Decimal128.NEGATIVE_ZERO to BigDecimal.ZERO,
            Decimal128.parse("-0.0") to BigDecimal("0.0"),
            Decimal128.parse("-0.00") to BigDecimal("0.00"),
            Decimal128.parse("-0E-6176") to BigDecimal("0E-6176"),
            Decimal128.parse("-0E+6111") to BigDecimal("0E+6111"),
        )
        negativeZeros.forEach { (bson, expected) ->
            val node = ExactBson.node(bson)
            node.isBigDecimal.assert().describedAs("node for $bson").isTrue()
            node.decimalValue().assert().describedAs("exact scale and value for $bson").isEqualTo(expected)
        }

        val nonZeroAndPositive = listOf(
            Decimal128.POSITIVE_ZERO to BigDecimal.ZERO,
            Decimal128.parse("-123.45") to BigDecimal("-123.45"),
            Decimal128.parse("-1E-6176") to BigDecimal("-1E-6176"),
            Decimal128.parse("123.45") to BigDecimal("123.45"),
        )
        nonZeroAndPositive.forEach { (bson, expected) ->
            val node = ExactBson.node(bson)
            node.isBigDecimal.assert().describedAs("node for $bson").isTrue()
            node.decimalValue().assert().describedAs("exact value for $bson").isEqualTo(expected)
        }

        listOf(
            Decimal128.NaN,
            Decimal128.POSITIVE_INFINITY,
            Decimal128.NEGATIVE_INFINITY,
        ).forEach { nonFinite ->
            ExactBson.node(nonFinite).isNull.assert().describedAs("non-finite $nonFinite").isTrue()
        }
    }

    @Test
    fun `snapshot read, json serialization and aggregation document paths handle Decimal128 negative zero (#9310)`() {
        val state = Document("balance", Decimal128.parse("-0.00"))
            .append("nested", Document("underflow", Decimal128.parse("-0E-6176")))
            .append("values", listOf(Decimal128.NEGATIVE_ZERO, Decimal128.parse("-0.0")))
        val snapshot = Document("tenant_id", "t1")
            .append("aggregate_id", "a1")
            .append("version", 1)
            .append("deleted", false)
            .append("state", state)

        val record = MongoSnapshotDocuments.record(snapshot)
        record.path("state").path("balance").decimalValue().assert().isEqualTo(BigDecimal("0.00"))
        record.path("state").path("nested").path("underflow").decimalValue().assert().isEqualTo(BigDecimal("0E-6176"))
        record.path("state").path("values")[0].decimalValue().assert().isEqualTo(BigDecimal.ZERO)
        record.path("state").path("values")[1].decimalValue().assert().isEqualTo(BigDecimal("0.0"))

        ExactBson.json(Document("balance", Decimal128.parse("-0.00"))).assert().isEqualTo("""{"balance":0.00}""")

        val aggregationRow = ExactBson.node(
            Document("avg", Decimal128.parse("-0E-6176"))
                .append("band", Decimal128.parse("-0.0")),
        )
        aggregationRow.path("avg").decimalValue().assert().isEqualTo(BigDecimal("0E-6176"))
        aggregationRow.path("band").decimalValue().assert().isEqualTo(BigDecimal("0.0"))
    }

    @Test
    fun `node returns BigIntegerNode for Decimal128 of scale 0 outside 64 bits and reads into typed BigInteger (#10813)`() {
        val values = listOf(
            "9223372036854775808",
            "-9223372036854775809",
            "10000000000000000000",
            "10000000000000000002",
            "9".repeat(34),
            "-" + "9".repeat(34),
        )
        val mapper = WowJson.mapper
        values.forEach { text ->
            val json = """{"wei":$text}"""
            val document = ExactBson.document(json)
            val node = ExactBson.node(document)
            node.assert().describedAs("tree parity for $text").isEqualTo(mapper.readTree(json))
            val field = node.path("wei")
            field.isBigInteger.assert().describedAs("BigIntegerNode for $text").isTrue()
            mapper.treeToValue(field, BigInteger::class.java).assert().isEqualTo(BigInteger(text))
            mapper.treeToValue(field, BigDecimal::class.java).assert().isEqualTo(BigDecimal(text))
            mapper.treeToValue(field, Double::class.java).assert().isEqualTo(text.toDouble())
            ExactBson.json(document).assert().isEqualTo(json)
        }
    }

    @Test
    fun `node keeps Decimal128 within 64 bits or with non-zero scale as DecimalNode (#10813)`() {
        val decimals = listOf(
            Decimal128.parse("9223372036854775807") to BigDecimal("9223372036854775807"),
            Decimal128.parse("-9223372036854775808") to BigDecimal("-9223372036854775808"),
            Decimal128.POSITIVE_ZERO to BigDecimal.ZERO,
            Decimal128.NEGATIVE_ZERO to BigDecimal.ZERO,
            Decimal128.parse("10000000000000000002.0") to BigDecimal("10000000000000000002.0"),
            Decimal128.parse("1E+20") to BigDecimal("1E+20"),
            Decimal128.parse("2.000000000000000000000000000000000E+34") to
                BigDecimal("2.000000000000000000000000000000000E+34"),
            Decimal128.parse("-0E+6111") to BigDecimal("0E+6111"),
        )
        decimals.forEach { (bson, expected) ->
            val node = ExactBson.node(bson)
            node.isBigDecimal.assert().describedAs("DecimalNode for $bson").isTrue()
            node.decimalValue().assert().describedAs("exact value and scale for $bson").isEqualTo(expected)
        }
    }
}
