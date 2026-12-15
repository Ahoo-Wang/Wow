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

package me.ahoo.wow.runtime.cluster

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.log.HandoffOptions
import me.ahoo.wow.runtime.state.SharedStateOptions
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.exc.MismatchedInputException
import java.math.BigDecimal

/**
 * Verifies the zero-tree [ForwardCodec] path ([ClusterCodec.wireForForward] -> [ClusterCodec.encode] ->
 * [ClusterCodec.decodeCommand] -> [ClusterCodec.command]) round-trips all command, metadata, UTF-8, exact decimal,
 * write-only, unknown-field, and error shapes identically without materializing `JsonNode` DOM trees on the hot path.
 */
class ForwardCodecTest {
    data class RichCommand(
        val amount: BigDecimal,
        val note: String,
        val tags: List<String> = emptyList(),
        val meta: Map<String, Any?> = emptyMap(),
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val secretPin: String? = null,
    )

    data class ScalarBody(val ok: Boolean)
    data class Recorded(val amount: BigDecimal)
    class Ledger {
        var total: BigDecimal = BigDecimal.ZERO
    }

    private val model = aggregate<Ledger>("bank", "ledger") {
        initial { Ledger() }
        decide<RichCommand>(Creation.ALLOWED) { _, body -> Decision.events(Recorded(body.amount)) }
        decide<ScalarBody>(Creation.ALLOWED) { _, _ -> Decision.NoOp }
        evolve<Recorded> { total = total.add(it.amount) }
    }
    private val ref = model.type.ref("t-1", "led-1")

    @Test
    fun `zero-tree forward round-trips rich UTF-8, escaped braces, exact decimals, write-only fields, and metadata`() {
        val caller = Caller.of(
            "t-1",
            Scope("owner-1", "space-1"),
            "alice",
            crossScope = true,
            attributes = mapOf("roles" to listOf("admin")),
        )
        val command = Command(
            id = "c-rich",
            requestId = "r-rich",
            ref = ref,
            body = RichCommand(
                amount = BigDecimal("1234.50"),
                note = "转账 🎉 {\"escaped\":\"a\\\"}\"} [end]",
                tags = listOf("a", "b\"c", "中文"),
                meta = mapOf("fee" to BigDecimal("0.10"), "nested" to mapOf("k" to "v}")),
                secretPin = "9876",
            ),
            expectedVersion = 7,
            scope = Scope("owner-1", "space-1"),
            headers = mapOf("x-app" to "mobile", "x-region" to "us-central1"),
            causation = Causation("root-1", "bank.ledger/t-1/led-0@6"),
            operator = Operator("alice", "t-0", actedElsewhere = true),
            caller = caller,
            assigned = true,
            decidedAt = 1760950800123L,
        )
        val wait = WaitContext(
            "w-rich",
            Origin("bank-service", "node-1"),
            listOf(Hop.committed("bank")),
            1760950810000L,
        )
        val transport = Transport(wait = wait, trace = mapOf("traceparent" to "00-1234-5678-01"))

        val wire = ClusterCodec.wireForForward(model, command)
        wire.rawBodyText.assert().isNotNull()
        wire.rawBodyBytes.assert().isNull()

        val forward = ForwardCommand(command = wire, transport = transport, deadline = 1760950810000L)
        val encoded = ClusterCodec.encode(forward)

        // Wire JSON preserves exact decimal scale and write-only fields identically to tree-based wire.
        val treeWire = ClusterCodec.wire(model, command)
        val treeEncoded = ClusterCodec.encode(
            ForwardCommand(
                command = treeWire,
                transport = transport,
                deadline = 1760950810000L,
            ),
        )
        ClusterCodec.mapper.readTree(encoded).assert().isEqualTo(ClusterCodec.mapper.readTree(treeEncoded))

        val decoded = ClusterCodec.decodeCommand(encoded)
        decoded.command.rawBodyBytes.assert().isNotNull()

        // Decodes directly from raw UTF-8 body bytes into the POJO without building a JsonNode tree.
        val read = ClusterCodec.command(model, decoded.command) as WireCommand.Of
        read.command.assert().isEqualTo(command)
        (read.command.body as RichCommand).amount.assert().isEqualTo(BigDecimal("1234.50"))
        (read.command.body as RichCommand).secretPin.assert().isEqualTo("9876")
        decoded.transport.assert().isEqualTo(transport)
        decoded.deadline.assert().isEqualTo(1760950810000L)

        // Lazy .body materialization and structural equality remain 100% compatible.
        decoded.assert().isEqualTo(forward)
    }

    @Test
    fun `zero-tree decode handles unknown null properties, rejects unknown non-null and NUL characters, and validates types`() {
        // Unknown null property is tolerated (#7534).
        val withUnknownNull = """
            {
              "format": 1,
              "command": {
                "type": "bank.ledger.RichCommand",
                "id": "c-1",
                "requestId": "r-1",
                "ref": {"type": {"context": "bank", "name": "ledger"}, "tenantId": "t-1", "id": "led-1"},
                "body": {"amount": 10.00, "note": "ok", "futureField": null}
              },
              "deadline": 1000
            }
        """.trimIndent().toByteArray()
        val decodedNull = ClusterCodec.decodeCommand(withUnknownNull)
        val ok = ClusterCodec.command(model, decodedNull.command) as WireCommand.Of
        (ok.command.body as RichCommand).amount.assert().isEqualTo(BigDecimal("10.00"))

        // Unknown non-null property is refused as Malformed.
        val withUnknownValue = String(withUnknownNull).replace("\"futureField\": null", "\"futureField\": 42")
        val decodedUnknown = ClusterCodec.decodeCommand(withUnknownValue.toByteArray())
        val malformed = ClusterCodec.command(model, decodedUnknown.command) as WireCommand.Malformed
        malformed.error.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)

        // NUL character in raw body bytes is refused as Malformed.
        val withNul = String(withUnknownNull).replace("\"ok\"", "\"bad\\u0000val\"")
        val decodedNul = ClusterCodec.decodeCommand(withNul.toByteArray())
        val nulRefused = ClusterCodec.command(model, decodedNul.command) as WireCommand.Malformed
        nulRefused.error.message.assert().contains("\\u0000")

        // UTF-8 BOM falls back cleanly.
        val bomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + withUnknownNull
        ClusterCodec.decodeCommand(bomBytes).command.id.assert().isEqualTo("c-1")

        // Null body, missing fields, trailing tokens, and strict primitive errors are rejected cleanly.
        val bodyJson = """{"amount": 10.00, "note": "ok", "futureField": null}"""
        val nullBody = String(withUnknownNull).replace(bodyJson, "null")
        val decodedNullBody = ClusterCodec.decodeCommand(nullBody.toByteArray())
        (ClusterCodec.command(model, decodedNullBody.command) is WireCommand.Malformed).assert().isTrue()

        val wrongFormatType = assertThrows<MismatchedInputException> {
            ClusterCodec.decodeCommand("""{"format":"bad"}""".toByteArray())
        }
        wrongFormatType.path.single().propertyName.assert().isEqualTo("format")

        assertThrows<UnknownFormatException> {
            ClusterCodec.decodeCommand(String(withUnknownNull).replace("\"format\": 1", "\"format\": 2").toByteArray())
        }
        assertThrows<MismatchedInputException> {
            ClusterCodec.decodeCommand((String(withUnknownNull) + " {}").toByteArray())
        }
    }

    @Test
    fun `handoff and shared-state default capacities are raised to absorb multi-node bursts`() {
        HandoffOptions().capacity.assert().isEqualTo(4_096)
        SharedStateOptions().capacity.assert().isEqualTo(65_536)
        SharedStateOptions.DEFAULT_CAPACITY.assert().isEqualTo(65_536)
    }

    @Test
    fun `fromRawBytes and fromRawText factories default optional fields and re-encode identically`() {
        val rawText = """{"amount":42.50,"note":"raw"}"""
        val rawBytes = rawText.toByteArray()

        val fromBytes = CommandWire.fromRawBytes(
            type = "bank.ledger.RichCommand",
            id = "c-bytes",
            requestId = "r-bytes",
            ref = ref,
            rawBodyBytes = rawBytes,
        )
        fromBytes.expectedVersion.assert().isNull()
        fromBytes.scope.assert().isEqualTo(Scope.NONE)
        fromBytes.headers.assert().isEmpty()
        fromBytes.relayed.assert().isFalse()
        fromBytes.assigned.assert().isFalse()
        fromBytes.decidedAt.assert().isNull()

        val fromText = CommandWire.fromRawText(
            type = "bank.ledger.RichCommand",
            id = "c-bytes",
            requestId = "r-bytes",
            ref = ref,
            rawBodyText = rawText,
        )
        fromText.expectedVersion.assert().isNull()
        fromText.scope.assert().isEqualTo(Scope.NONE)
        fromText.headers.assert().isEmpty()
        fromText.assert().isEqualTo(fromBytes)

        // Encoding a decoded wire carrying rawBodyBytes preserves the exact payload.
        val reEncoded = ClusterCodec.encode(ForwardCommand(command = fromBytes, deadline = 999L))
        val reDecoded = ClusterCodec.decodeCommand(reEncoded)
        val parsed = ClusterCodec.command(model, reDecoded.command) as WireCommand.Of
        (parsed.command.body as RichCommand).amount.assert().isEqualTo(BigDecimal("42.50"))
        (parsed.command.body as RichCommand).note.assert().isEqualTo("raw")
    }

    @Test
    fun `streaming decoder handles unassigned null id, empty scope, ignored fields, and array bodies`() {
        val base = validForwardTemplate()
        val valid = ClusterCodec.decodeCommand(base.toByteArray())
        valid.command.ref.id.assert().isEqualTo(me.ahoo.wow.api.aggregate.AggregateRef.UNASSIGNED)
        valid.command.scope.assert().isEqualTo(Scope.NONE)
        valid.command.decidedAt.assert().isNull()
        valid.command.expectedVersion.assert().isNull()

        val arrayBody = base.replace("""{"amount": 5.00, "note": "ok"}""", """[1, 2, 3]""")
        val decodedArray = ClusterCodec.decodeCommand(arrayBody.toByteArray())
        String(decodedArray.command.rawBodyBytes!!).assert().isEqualTo("[1, 2, 3]")
    }

    @Test
    fun `streaming decoder rejects missing fields, invalid refs or scopes, and strict primitive mismatches`() {
        val base = validForwardTemplate()
        val invalidPayloads = listOf(
            base.replace(""""deadline": 5000""", """"extra": 1"""),
            """{"format":1,"command":123,"deadline":1}""",
            """{"format":1,"command":{"type":"t","id":"1","requestId":"1","ref":"bad","body":{}},"deadline":1}""",
            """{"format":1,"command":{"type":"t","id":"1","requestId":"1","ref":{"type":"bad","tenantId":"t"},"body":{}},"deadline":1}""",
            base.replace(""""tenantId": "t-1"""", """"tenantId": "   """"),
            base.replace(""""id": null""", """"id": "${me.ahoo.wow.api.aggregate.AggregateRef.UNASSIGNED}""""),
            base.replace("""{"ownerId": null, "spaceId": null, "ignoredScope": true}""", """"bad""""),
            base.replace(""""ownerId": null""", """"ownerId": "   """"),
            base.replace(""""headers": {}""", """"headers": []"""),
            base.replace(""""deadline": 5000""", """"deadline": "5000""""),
            base.replace(""""type": "bank.ledger.RichCommand"""", """"type": 99"""),
            base.replace(""""headers": {}""", """"headers": {}, "relayed": "true""""),
        )
        for (payload in invalidPayloads) {
            assertThrows<MismatchedInputException> {
                ClusterCodec.decodeCommand(payload.toByteArray())
            }
        }
    }

    private fun validForwardTemplate(): String = """
        {
          "format": 1,
          "command": {
            "type": "bank.ledger.RichCommand",
            "id": "c-v",
            "requestId": "r-v",
            "ref": {
              "type": {"context": "bank", "name": "ledger", "ignoredTypeExtra": 1},
              "tenantId": "t-1",
              "id": null,
              "ignoredRefExtra": [1, 2]
            },
            "body": {"amount": 5.00, "note": "ok"},
            "expectedVersion": null,
            "scope": {"ownerId": null, "spaceId": null, "ignoredScope": true},
            "headers": {},
            "decidedAt": null
          },
          "deadline": 5000
        }
    """.trimIndent()
}
