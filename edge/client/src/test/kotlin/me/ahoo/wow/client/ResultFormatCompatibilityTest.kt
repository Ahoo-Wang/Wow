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

package me.ahoo.wow.client

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.spi.call.OutgoingCall
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.MissingNode
import tools.jackson.databind.node.NullNode
import java.net.http.HttpHeaders

/**
 * M3 (#8637): Kotlin clients check [CommandResult.format]; an unsupported format is treated as "no result I can read"
 * (`wow.command.unknown`, retried with the same request id), and a problem carrying a result of an unsupported format
 * drops that result while keeping the problem's own status, code and retry advice. JSON `null` is no result either
 * (#11171).
 */
class ResultFormatCompatibilityTest {
    data class Deliver(val text: String)

    private val peer = FakePeer()
    private val ref = BOX.ref("t1", "b-1")
    private val alice = Caller.of(tenantId = "t1", subject = "alice")

    @AfterEach
    fun close() {
        peer.close()
    }

    private fun rawResult(format: Int? = 1, extra: String = ""): String {
        val formatMember = format?.let { """"format":$it,""" }.orEmpty()
        return """
            {
              $formatMember
              "commandId": "c-1",
              "requestId": "r-1",
              "correlationId": "c-1",
              "ref": {"type": {"context": "mail", "name": "box"}, "tenantId": "t1", "id": "b-1"},
              "hop": {"stage": "committed", "context": "mail"},
              "function": {"kind": "command", "context": "mail", "processor": "box", "name": "Deliver"},
              "status": "succeeded",
              "version": 1,
              "signalTime": 100
              $extra
            }
        """.trimIndent()
    }

    private fun commandClient(mode: ClientMode = ClientMode.Service("order-service")) = WowClient.open(
        mode,
        EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
        WowClientOptions(retry = RetryPolicy.NONE),
        contracts = contractOf(BOX, Deliver::class.java),
    ).commands

    private fun commandCaller(): HttpCommandCaller = HttpCommandCaller(
        mapOf("mail" to peer.base),
        service = "order-service",
        contracts = contractOf(BOX, Deliver::class.java).map { it.manifest },
    )

    @Test
    fun `CommandResults reads format 1 and omitted format, ignores unknown members, and rejects format 2`() {
        CommandResults.read(rawResult(format = 1, extra = ""","futureMember":42""").toByteArray())
            .format.assert().isEqualTo(CommandResult.FORMAT)
        CommandResults.read(rawResult(format = null).toByteArray())
            .format.assert().isEqualTo(CommandResult.FORMAT)

        assertThrows<IllegalArgumentException> {
            CommandResults.read(rawResult(format = 2).toByteArray())
        }.message.assert().contains("format 2")
        CommandResults.readOrNull(rawResult(format = 2).toByteArray()).assert().isNull()
        CommandResults.readOrNull(rawResult(format = 0).toByteArray()).assert().isNull()
    }

    @Test
    fun `CommandResults refuses JSON null as no result, and reads it as null where none may be there`() {
        assertThrows<IllegalArgumentException> { CommandResults.read("null".toByteArray()) }
            .message.assert().isEqualTo("JSON null is no command result.")
        CommandResults.readOrNull("null".toByteArray()).assert().isNull()
        CommandResults.readOrNull(NullNode.instance).assert().isNull()
        CommandResults.readOrNull(MissingNode.getInstance()).assert().isNull()
    }

    @Test
    fun `a 200 answer or a stage event of JSON null leaves the command unknown on every path`(): Unit = runBlocking {
        val request = CommandRequest.builder(ref, Deliver("hi")).requestId("r-1").wait(WaitPlan.COMMITTED).build()
        val service = commandClient().of(alice)
        val user = commandClient(ClientMode.User { emptyMap() })
        val whole = Reply(200, mapOf("Content-Type" to "application/json"), "null".toByteArray())
        val event = Reply.events("event:committed\ndata:null\n\nevent:end\ndata:{\"reason\":\"complete\"}\n\n")
        val call = OutgoingCall(
            type = "mail.box.Deliver",
            command = Command("c-1", "r-1", ref, mapOf("text" to "hi"), causation = Causation("root", "o.o/t1/o-1@1")),
        )
        val paths = listOf<Triple<String, Reply, suspend () -> Any?>>(
            Triple("wait", whole) { service.wait(request) },
            Triple("send", whole) { service.send(CommandRequest.builder(ref, Deliver("hi")).requestId("r-1").build()) },
            Triple("service stream", whole) { service.stream(request).toList() },
            Triple("user stream, whole", whole) { user.stream(request).toList() },
            Triple("user stream, event", event) { user.stream(request).toList() },
            Triple("saga call", whole) { commandCaller().call(call) },
        )
        paths.forEach { (name, reply, path) ->
            peer.reply(reply)
            val failure = runCatching { path() }.exceptionOrNull()
            failure.assert().describedAs(name).isInstanceOf(WowProblemException::class.java)
            (failure as WowProblemException).code.assert().describedAs(name).isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            failure.status.assert().describedAs(name).isEqualTo(503)
            failure.retry.assert().describedAs(name).isEqualTo(RetryAdvice.SAME_REQUEST)
            failure.message.assert().describedAs(name).contains("holds no result this client reads")
        }
    }

    @Test
    fun `Problems drops a nested result of an unsupported format while keeping status, code and retry advice`() {
        val body = """
            {
              "type": "urn:wow:error:wow.command.busy",
              "title": "Command busy",
              "status": 429,
              "detail": "Busy.",
              "code": "wow.command.busy",
              "retry": "same-request",
              "result": ${rawResult(format = 2)}
            }
        """.trimIndent()
        val problem = Problems.read(429, HttpHeaders.of(emptyMap()) { _, _ -> true }, body.toByteArray())
        problem.status.assert().isEqualTo(429)
        problem.code.assert().isEqualTo(FrameworkCodes.COMMAND_BUSY)
        problem.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
        problem.result.assert().isNull()
    }

    @Test
    fun `HttpCommandClient answers wow-command-unknown for format 2 on wait, send, SSE stream and whole stream`(): Unit =
        runBlocking {
            val request = CommandRequest.builder(ref, Deliver("hi")).requestId("r-1").build()
            val streamRequest = CommandRequest.builder(ref, Deliver("hi"))
                .requestId("r-1")
                .wait(WaitPlan.COMMITTED)
                .build()
            val format2Json =
                Reply(200, mapOf("Content-Type" to "application/json"), rawResult(format = 2).toByteArray())

            // wait() with format 2
            peer.reply(format2Json)
            val waitFailure = assertThrows<WowProblemException> { commandClient().of(alice).wait(request) }
            waitFailure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            waitFailure.status.assert().isEqualTo(503)
            waitFailure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)

            // send() with format 2
            peer.reply(format2Json)
            val sendFailure = assertThrows<WowProblemException> { commandClient().of(alice).send(request) }
            sendFailure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            sendFailure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)

            // User-mode stream() receiving whole JSON with format 2
            val userClient = commandClient(ClientMode.User { emptyMap() })
            peer.reply(format2Json)
            val wholeFailure = assertThrows<WowProblemException> {
                userClient.stream(streamRequest).toList()
            }
            wholeFailure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            wholeFailure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)

            // User-mode stream() receiving SSE event with format 2
            val sse = "id:0\nevent:committed\ndata:${rawResult(format = 2).replace("\n", "")}\n\n" +
                "event:end\ndata:{\"reason\":\"complete\",\"resumable\":false}\n\n"
            peer.reply(Reply.events(sse))
            val sseFailure = assertThrows<WowProblemException> {
                userClient.stream(streamRequest).toList()
            }
            sseFailure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            sseFailure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
        }

    @Test
    fun `HttpCommandCaller answers wow-command-unknown for format 2 or unknown status, and keeps problem on unknown status`():
        Unit = runBlocking {
        val call = OutgoingCall(
            type = "mail.box.Deliver",
            command = Command(
                "c-1",
                "r-1",
                ref,
                mapOf("text" to "hi"),
                causation = Causation("root", "order.order/t1/o-1@1"),
            ),
        )

        // 200 OK with unsupported format 2 -> wow.command.unknown (503, SAME_REQUEST)
        peer.reply(Reply(200, mapOf("Content-Type" to "application/json"), rawResult(format = 2).toByteArray()))
        val formatFailure = assertThrows<WowProblemException> { commandCaller().call(call) }
        formatFailure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        formatFailure.status.assert().isEqualTo(503)
        formatFailure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)

        // 200 OK with unknown status -> wow.command.unknown (503, SAME_REQUEST), never treated as success
        val unknownStatus = rawResult(format = 1).replace(""""status": "succeeded"""", """"status": "deferred"""")
        peer.reply(Reply(200, mapOf("Content-Type" to "application/json"), unknownStatus.toByteArray()))
        val unknownOk = assertThrows<WowProblemException> { commandCaller().call(call) }
        unknownOk.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        unknownOk.status.assert().isEqualTo(503)
        unknownOk.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)

        // 502 Problem carrying a result with unknown status -> throws the problem instead of returning the result
        val problemBody = """
            {
              "type": "urn:wow:error:wow.command.failed",
              "title": "Command failed",
              "status": 502,
              "detail": "Unknown status.",
              "code": "wow.command.failed",
              "retry": "none",
              "result": $unknownStatus
            }
        """.trimIndent()
        peer.reply(Reply(502, mapOf("Content-Type" to "application/problem+json"), problemBody.toByteArray()))
        val unknownProblem = assertThrows<WowProblemException> { commandCaller().call(call) }
        unknownProblem.code.assert().isEqualTo(FrameworkCodes.COMMAND_FAILED)
        unknownProblem.status.assert().isEqualTo(502)
        unknownProblem.retry.assert().isEqualTo(RetryAdvice.NONE)
    }
}
