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

package me.ahoo.wow.runtime.command

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.io.File

/**
 * The wire forms the protocols reference page shows (`documentation/docs/{en,zh}/reference/protocols.md`, design 08):
 * each sample in `src/test/resources/protocols/` is what Wow writes for the values below, so the page's examples are
 * the protocol as it is. A change of a wire form fails here; rerun with `WOW_UPDATE_PROTOCOL_SAMPLES=true` to rewrite
 * the samples, and review the page with them.
 */
class ProtocolSamplesTest {
    private val account = AggregateType("bank", "account")
    private val ref = account.ref("t1", "alice")
    private val operator = Operator("u-42", "t1")
    private val wait = WaitContext(
        "w-7",
        Origin("bank-service", "bank-1", "10.0.0.5:9090"),
        listOf(Hop.snapshot("bank")),
        1760950810000,
    )

    @Test
    fun `a published state event`() {
        val record = StateEventRecord(
            ref = ref,
            version = 2,
            commandId = "c-2",
            requestId = "r-2",
            commandType = "bank.account.Deposit",
            commitTime = 1760950800000,
            events = listOf(StateEventPayload("bank.account.Deposited", 1, tree("""{"amount":100}"""))),
            state = PublishedState(2, FINGERPRINT, tree("""{"owner":"Alice","balance":100}""")),
            scope = Scope("u-42"),
            headers = mapOf(RequestFacts.APP_ID to "teller-app"),
            operator = operator,
        )
        check("state-event", EnvelopeCodec.message(record).value)
    }

    @Test
    fun `a command sent to another context`() {
        val execution = ExecutionId(
            "bank",
            "TransferSaga.onRequested",
            AggregateType("bank", "transfer").ref("t1", "tr-9"),
            1
        )
        val wire = ClusterCodec.wire(
            "bank.account.Withdraw",
            Command(
                "c-3",
                "wow:b3281c3c-75c1-38a4-8549-5990c7fa0812",
                ref,
                mapOf("amount" to 30),
                causation = Causation("c-1", "bank.transfer/t1/tr-9@1"),
                operator = operator,
            ),
            ReplyTo.of("bank", execution),
        )
        check("command", CommandMessages.command(wire, 5, wait).value)
    }

    @Test
    fun `a saga's schedule is sent with its command as an object, byte for byte`() {
        val transfer = AggregateType("bank", "transfer").ref("t1", "tr-9")
        val execution = ExecutionId("bank", "TransferSaga.onRequested", transfer, 1)
        val command = tree("""{"reason":"expired","fee":2.50}""") as ObjectNode
        val set = SetSchedule.of("expire", ScheduleRule.After(60_000), "bank.account.Close", command)
        val wire = ClusterCodec.wire(
            Schedules.SET_SCHEDULE,
            Command("c-4", "wow:9fd7e051-be7d-3cc1-a1df-16ac100c3306", ref, set, operator = operator),
            ReplyTo.of("bank", execution),
        )
        val sent = String(CommandMessages.command(wire, 5, wait).value)
        sent.assert().contains(
            """"body":{"key":"expire","rule":{"type":"after","millis":60000},"commandType":"bank.account.Close",""" +
                """"command":{"reason":"expired","fee":2.50}}""",
        )
    }

    @Test
    fun `a rejection receipt`() {
        val rejected = CommandReceipt.Rejected<Any>(
            "c-3",
            "bank.account.Withdraw",
            ref,
            ErrorInfo("bank.account.insufficient-balance", "The balance is 20."),
            Causation("c-1", "bank.transfer/t1/tr-9@1"),
            ExecutionId("bank", "TransferSaga.onRequested", AggregateType("bank", "transfer").ref("t1", "tr-9"), 1),
            operator,
            Scope("u-42"),
            version = 4,
        )
        check("command-receipt", CommandMessages.receipt(rejected).value)
    }

    @Test
    fun `a wait signal`() {
        val result = CommandResult.succeeded(
            commandId = "c-2",
            requestId = "r-2",
            correlationId = "c-2",
            ref = ref,
            hop = Hop.snapshot("bank"),
            function = FunctionInfo(FunctionKind.SYSTEM, "bank", "wow", "snapshot"),
            version = 2,
            signalTime = 1760950800042,
        )
        check("wait-signal", ClusterCodec.encode(WaitSignal(waitId = "w-7", result = result)))
    }

    private fun check(name: String, bytes: ByteArray) {
        val actual = pretty(WowJson.mapper.readTree(bytes)) + "\n"
        val file = File(SAMPLES, "$name.json")
        if (System.getenv(UPDATE) == "true") {
            file.parentFile.mkdirs()
            file.writeText(actual)
        }
        actual.assert().describedAs("$file, rewritten with $UPDATE=true").isEqualTo(file.readText())
    }

    private fun tree(json: String): JsonNode = WowJson.mapper.readTree(json)

    private companion object {
        const val UPDATE = "WOW_UPDATE_PROTOCOL_SAMPLES"

        /** A state schema fingerprint as the kernel computes it: the first 16 hex characters of a SHA-256. */
        const val FINGERPRINT = "43bfa906ccc015f9"
        val SAMPLES = File("src/test/resources/protocols")

        /** [node] with two spaces of indentation and `"name": value`, as the page shows it. */
        fun pretty(node: JsonNode, indent: String = ""): String {
            val inner = "$indent  "
            return when {
                node.isObject && node.isEmpty -> "{}"
                node.isArray && node.isEmpty -> "[]"
                node.isObject -> node.properties().joinToString(",\n", "{\n", "\n$indent}") { (key, value) ->
                    "$inner${WowJson.mapper.writeValueAsString(key)}: ${pretty(value, inner)}"
                }

                node.isArray -> node.joinToString(",\n", "[\n", "\n$indent]") { "$inner${pretty(it, inner)}" }
                else -> WowJson.mapper.writeValueAsString(node)
            }
        }
    }
}
