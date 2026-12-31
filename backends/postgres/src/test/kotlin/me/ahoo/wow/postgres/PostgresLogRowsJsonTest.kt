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

package me.ahoo.wow.postgres

import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.reservation.ReservationKey
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.sql.ResultSet

/**
 * Verifies streaming JSON encoding and decoding in [PostgresLogRows] preserve exact wire semantics, escaping, UTF-8,
 * exact decimals, field ordering, empty containers, and rejection of malformed inputs.
 */
class PostgresLogRowsJsonTest {
    @Test
    fun `encodeEvents matches Jackson tree output across empty, multi-event, escaped, UTF-8, and all JSON body kinds`() {
        PostgresLogRows.encodeEvents(emptyList()).assert().isEqualTo("[]")

        val events = listOf(
            EventRecord("shop.order.Paid", 1, """{"amount":19.50,"scale":0.000,"neg":-42,"exp":1.25E-8}"""),
            EventRecord(
                "shop.order.\"Quoted\"\\slash/\b\u000C\n\r\t\u0001_ü_中文_😀",
                2,
                """{"nested":{"arr":[1,true,false,null,"brace } \" \\"]}}""",
            ),
            EventRecord("shop.order.EmptyObj", 3, "{}"),
            EventRecord("shop.order.NullBody", 4, "null"),
            EventRecord("shop.order.BoolTrue", 5, "true"),
            EventRecord("shop.order.BoolFalse", 6, "false"),
            EventRecord("shop.order.StringBody", 7, """"plain \"text\" \\ end""""),
            EventRecord("shop.order.ArrayBody", 8, """[1,"two",{"three":3.00}]"""),
            EventRecord("shop.order.NumberBody", 9, "123456789012345678901234567890.0500"),
        )

        val encoded = PostgresLogRows.encodeEvents(events)

        // Compare byte-for-byte against Jackson tree encoding.
        val expected = WowJson.mapper.createArrayNode().apply {
            events.forEach { event ->
                addObject()
                    .put("name", event.name)
                    .put("revision", event.revision)
                    .set("body", WowJson.mapper.readTree(event.body))
            }
        }.let(WowJson.mapper::writeValueAsString)

        encoded.assert().isEqualTo(expected)
        PostgresLogRows.decodeEvents(encoded).assert().containsExactlyElementsOf(events)

        // Lowercase scientific notation is preserved verbatim on round-trip and parses identically in Jackson.
        val lowerExp = listOf(EventRecord("shop.order.Sci", 1, """{"exp":1.25e-8}"""))
        val lowerEncoded = PostgresLogRows.encodeEvents(lowerExp)
        PostgresLogRows.decodeEvents(lowerEncoded).assert().containsExactlyElementsOf(lowerExp)
        val parsedExp = WowJson.mapper.readTree(lowerEncoded)[0]["body"]["exp"].decimalValue()
        parsedExp.compareTo(BigDecimal("1.25E-8")).assert().isEqualTo(0)
    }

    @Test
    fun `decodeEvents handles PostgreSQL jsonb key reordering, whitespace, escapes, and unknown fields`() {
        PostgresLogRows.decodeEvents("[]").assert().isEmpty()
        PostgresLogRows.decodeEvents(" [ \n\t ] ").assert().isEmpty()

        // PostgreSQL jsonb prints keys sorted by length then lexicographically with spaces after ':' and ',';
        // decoding compacts insignificant whitespace outside strings while keeping spaces inside string values intact.
        val pgJsonb = """
            [
              {
                "body": {"text": "a : \"b\" , \\c}d]e", "amount": 2.50, "flags": [true, false, null, -3.5E+2]},
                "name": "shop.order.Escaped\"\\\/\b\f\n\r\t\u0041\u00e9\u00E9\uD83D\uDE00",
                "extra": {"ignored": [1, {"k": "v"}]},
                "revision": 7
              },
              {
                "body": null,
                "name": "shop.order.Second",
                "revision": 1
              }
            ]
        """.trimIndent()

        val decoded = PostgresLogRows.decodeEvents(pgJsonb)
        decoded.size.assert().isEqualTo(2)
        decoded[0].name.assert().isEqualTo("shop.order.Escaped\"\\/\b\u000C\n\r\tAéé😀")
        decoded[0].revision.assert().isEqualTo(7)
        decoded[0].body.assert()
            .isEqualTo("""{"text":"a : \"b\" , \\c}d]e","amount":2.50,"flags":[true,false,null,-3.5E+2]}""")
        decoded[1].assert().isEqualTo(EventRecord("shop.order.Second", 1, "null"))
    }

    @Test
    fun `encodeHeaders and decodeStrings fast-path empty maps and preserve escapes, order, and UTF-8`() {
        PostgresLogRows.encodeHeaders(emptyMap()).assert().isEqualTo("{}")
        PostgresLogRows.decodeStrings("{}").assert().isEmpty()
        PostgresLogRows.decodeStrings(" { \n } ").assert().isEmpty()

        val headers = linkedMapOf(
            "app_id" to "checkout-web",
            "quote\"key" to "val\\with\nnewline\tand\u0007bell",
            "utf8" to "ü é 中文 😀",
        )
        val encoded = PostgresLogRows.encodeHeaders(headers)
        encoded.assert().isEqualTo(WowJson.mapper.writeValueAsString(headers))
        PostgresLogRows.decodeStrings(encoded).assert().isEqualTo(headers)
        PostgresLogRows.decodeStrings(""" { "a" : "1" , "b" : "2" } """).entries.map { it.key to it.value }
            .assert().containsExactly("a" to "1", "b" to "2")
    }

    @Test
    fun `streamOf decodes row with streaming events, headers and changed keys`() {
        val row = mockk<ResultSet>(relaxed = true) {
            every { getString("tenant_id") } returns "t1"
            every { getString("aggregate_id") } returns "ord-1"
            every { getInt("version") } returns 2
            every { getString("command_id") } returns "cmd-2"
            every { getString("request_id") } returns "req-2"
            every { getString("command_type") } returns "shop.order.Pay"
            every { getLong("commit_time") } returns 1_700_000_000_000L
            every { getString("events") } returns
                """[{"body": {"amount": 19.50}, "name": "shop.order.Paid", "revision": 1}]"""
            every { getString("owner_id") } returns "u-1"
            every { getString("space_id") } returns "sp-1"
            every { getString("correlation_id") } returns "corr-1"
            every { getString("causation_id") } returns "cause-1"
            every { getString("headers") } returns """{"app":"web"}"""
            every { getString("key_changes") } returns
                """{"hold":"h-1","reserved":[{"namespace":"order-no","digest":"$DIGEST"}]}"""
            every { getString("operator_id") } returns "op-1"
            every { getString("operator_tenant_id") } returns "t1"
            every { getBoolean("operator_acted_elsewhere") } returns false
            every { getString("access") } returns null
            every { getInt("access_version") } returns 0
            every { getInt("access_as_of_epoch") } returns 0
            every { wasNull() } returns true
        }

        val stream = PostgresLogRows("shop").streamOf("order", row)
        stream.assert().isEqualTo(
            EventStreamRecord(
                ref = AggregateType("shop", "order").ref("t1", "ord-1"),
                version = 2,
                commandId = "cmd-2",
                requestId = "req-2",
                commandType = "shop.order.Pay",
                commitTime = 1_700_000_000_000L,
                events = listOf(EventRecord("shop.order.Paid", 1, """{"amount":19.50}""")),
                scope = Scope("u-1", "sp-1"),
                causation = Causation("corr-1", "cause-1"),
                headers = mapOf("app" to "web"),
                operator = Operator("op-1", "t1", actedElsewhere = false),
                access = null,
                accessVersion = null,
                keyChanges = KeyChanges.of(reserved = listOf(ReservationKey("order-no", DIGEST)), hold = "h-1"),
            ),
        )
    }

    @Test
    fun `decodeEvents and decodeStrings reject malformed JSON inputs cleanly`() {
        val invalidEvents = listOf(
            "",
            "{}",
            "[] trailing",
            """[{"revision":1,"body":{}}]""",
            """[{"name":"a","body":{}}]""",
            """[{"name":"a","revision":1}]""",
            """[{"name":"unterminated,"revision":1,"body":{}}]""",
            """[{"name":"bad\\""",
            """[{"name":"bad\x","revision":1,"body":{}}]""",
            """[{"name":"bad\u12","revision":1,"body":{}}]""",
            """[{"name":"bad\u123g","revision":1,"body":{}}]""",
            """[{"name":"a","revision":"not-int","body":{}}]""",
            """[{"name":"a","revision":999999999999,"body":{}}]""",
            """[{"name":"a","revision":2147483648,"body":{}}]""",
            """[{"name":"a","revision":1,"body":}]""",
            """[{"name":"a","revision":1,"body":{}}]""".dropLast(2),
            """[{"name":"a","revision":1,"body":"unterminated}]""",
            """[{"name":"a","revision":1,"body":"bad\"""".dropLast(1),
            """[{"name":"a","revision":1,"body":tru}]""",
            """[{"name":"a","revision":1,"body":1.}]""",
            """[{"name":"a","revision":1,"body":1e}]""",
            """[{"name":"a","revision":1,"body":@}]""",
        )
        invalidEvents.forEach { bad ->
            assertThrows<IllegalArgumentException>("Expected failure for: $bad") {
                PostgresLogRows.decodeEvents(bad)
            }
        }

        val invalidHeaders = listOf(
            "[]",
            """{"a":"1"} extra""",
            """{"a":""",
            """{"a":"unterminated""",
        )
        invalidHeaders.forEach { bad ->
            assertThrows<IllegalArgumentException>("Expected failure for: $bad") {
                PostgresLogRows.decodeStrings(bad)
            }
        }
    }

    @Test
    fun `decodeEvents keeps a control character's lower-case escape as jsonb prints it`() {
        val body = """{"text":"unit\u001fseparator \u0001 tab\t end"}"""

        bodyOf(body).assert().isEqualTo(body)
        bodyOf(""""\u001f"""").assert().isEqualTo(""""\u001f"""")
    }

    @Test
    fun `decodeEvents reads bodies deeper and numbers longer than Jackson's default limits`() {
        val deep = "[".repeat(1_200) + """{"leaf":[]}""" + "]".repeat(1_200)
        bodyOf(deep).assert().isEqualTo(deep)

        val digits = "1234567890".repeat(200)
        val long = """{"integer":$digits,"decimal":-$digits.$digits}"""
        bodyOf(long).assert().isEqualTo(long)
        bodyOf(digits).assert().isEqualTo(digits)
    }

    @Test
    fun `decodeEvents keeps a number's sign of zero, exponent and scale verbatim`() {
        listOf("-0", "-0.0", "1E+3", "1e2", "1.25e-8", "-3.5E+2", "19.50", "0.000", "100000000000000000000.10")
            .forEach { number ->
                bodyOf(number).assert().isEqualTo(number)
                bodyOf("""{"n": $number, "a": [$number, $number]}""").assert()
                    .isEqualTo("""{"n":$number,"a":[$number,$number]}""")
            }
    }

    @Test
    fun `decodeEvents and decodeStrings refuse valid JSON of another shape than the one stored`() {
        val events = listOf(
            "null",
            "[1]",
            "[null]",
            "[[]]",
            "[] []",
            """[{"name":"a","revision":1,"body":{}}] 1""",
            """[{"name":"a","revision":1.0,"body":{}}]""",
            """[{"name":"a","revision":1e2,"body":{}}]""",
            """[{"name":"a","revision":null,"body":{}}]""",
            """[{"name":1,"revision":1,"body":{}}]""",
            """[{"name":null,"revision":1,"body":{}}]""",
        )
        events.forEach { other ->
            assertThrows<IllegalArgumentException>("Expected failure for: $other") {
                PostgresLogRows.decodeEvents(other)
            }
        }

        val headers = listOf("", "null", """"a"""", """{"a":1}""", """{"a":null}""", """{"a":{"b":"1"}}""", "{} {}")
        headers.forEach { other ->
            assertThrows<IllegalArgumentException>("Expected failure for: $other") {
                PostgresLogRows.decodeStrings(other)
            }
        }
    }

    @Test
    fun `a refusal names the place and never quotes the stored text`() {
        val malformedEvents = listOf(
            """[{"name":"a","revision":1,"body":$SECRET}]""",
            """[{"name":"a","revision":1,"body":{"card":"$SECRET" $SECRET}}]""",
            """[{"name":"a","revision":1,"body":{"$SECRET":"$SECRET\x"}}]""",
            """[{"name":"a","revision":1,"body":{"card":"$SECRET""",
            """[] $SECRET""",
        )
        malformedEvents.forEach { bad ->
            val refused = assertThrows<IllegalArgumentException> { PostgresLogRows.decodeEvents(bad) }
            refused.message.assert().startsWith("Stored JSON is malformed at character ")
            refused.assertQuotesNothing()
        }

        listOf(
            """["$SECRET"]""",
            """[{"name":["$SECRET"],"revision":1,"body":{}}]""",
            """[{"name":"$SECRET","revision":"$SECRET","body":{}}]""",
            """[{"name":"a","revision":$SECRET_NUMBER,"body":{}}]""",
            """[{"$SECRET":"$SECRET"}]""",
        ).forEach { bad ->
            assertThrows<IllegalArgumentException> { PostgresLogRows.decodeEvents(bad) }.assertQuotesNothing()
        }

        listOf(
            """{"$SECRET":$SECRET_NUMBER}""",
            """{"$SECRET":$SECRET}""",
            """{"a":"$SECRET""",
            """["$SECRET"]""",
        ).forEach { bad ->
            assertThrows<IllegalArgumentException> { PostgresLogRows.decodeStrings(bad) }.assertQuotesNothing()
        }
    }

    /** The body read back from a stored event whose body is [json]. */
    private fun bodyOf(json: String): String =
        PostgresLogRows.decodeEvents("""[{"body": $json, "name": "shop.order.Paid", "revision": 1}]""").single().body

    private fun IllegalArgumentException.assertQuotesNothing() {
        message.assert().doesNotContain(SECRET).doesNotContain(SECRET_NUMBER)
        cause.assert().isNull()
        suppressed.toList().assert().isEmpty()
    }

    private companion object {
        val DIGEST = "a1".repeat(32)
        const val SECRET = "s3cretPayload"
        const val SECRET_NUMBER = "31415926535897932384"
    }
}
