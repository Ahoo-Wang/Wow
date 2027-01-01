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
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * D484 N8: a server adds events and `end` reasons only once both clients take them. A user's command stream skips an
 * event this client does not know, never reading it as a result, and takes only an `end` of reason `complete` as the
 * stream's whole: another reason leaves the outcome unknown, as a stream without its `end` does.
 */
class HttpCommandStreamEventsTest {
    data class DeliverItems(val items: List<String>)

    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private val ref = BOX.ref("t1", "a b")

    private val user = WowClient.openUser(
        UserCredential.NONE,
        EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
        contracts = contractOf(BOX, DeliverItems::class.java),
    ).commands

    private fun stream() = user.stream(CommandRequest.to(ref, DeliverItems(emptyList())))

    private val accepted = WowJson.mapper.writeValueAsString(resultOf(ref, hop = Hop.accepted("mail")))

    @Test
    fun `an event this client does not know should be skipped, never read as a result`(): Unit = runBlocking {
        val committed = WowJson.mapper.writeValueAsString(resultOf(ref))
        peer.reply(
            Reply.events(
                "id: 0\nevent: accepted\ndata: $accepted\n\n",
                "event:\ndata: {\"hop\":{\"stage\":\"\"}}\n\n",
                "event: progress\ndata: {\"done\":1}\n\n",
                "event: progress\ndata: not-json-at-all\n\n",
                "event: progress\ndata: {\"hop\":\"not-object\"}\n\n",
                "event: progress\ndata: {\"hop\":{}}\n\n",
                "event: progress\ndata: {\"hop\":{\"stage\":123}}\n\n",
                "event: heartbeat\ndata: null\n\n",
                "event: notice\ndata: $committed\n\n",
                "id: 1\nevent: committed\ndata: $committed\n\n",
                END,
            ),
        )
        stream().toList().map { it.hop.stage }.assert().containsExactly(Stage.ACCEPTED, Stage.COMMITTED)
    }

    @Test
    fun `a newer minor stage event whose hop stage matches its event name should be emitted, and a malformed one should fail unknown`():
        Unit = runBlocking {
        val committed = WowJson.mapper.writeValueAsString(resultOf(ref))
        val indexed = committed.replace(""""stage":"committed"""", """"stage":"indexed"""")
        peer.reply(
            Reply.events(
                "id: 0\nevent: committed\ndata: $committed\n\n",
                "id: 1\nevent: indexed\ndata: $indexed\n\n",
                END,
            ),
        )
        stream().toList().map { it.hop.stage }.assert().containsExactly(Stage.COMMITTED, Stage.UNKNOWN)

        peer.reply(
            Reply.events(
                "id: 0\nevent: committed\ndata: $committed\n\n",
                "id: 1\nevent: indexed\ndata: {\"hop\":{\"stage\":\"indexed\"}}\n\n",
                END,
            ),
        )
        val emitted = mutableListOf<CommandResult>()
        val failure = caught<WowProblemException> { runBlocking { stream().toList(emitted) } }
        emitted.map { it.hop.stage }.assert().containsExactly(Stage.COMMITTED)
        failure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        failure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
    }

    @Test
    fun `an unnamed SSE event on a command stream should be skipped, while a single JSON answer still yields its result`():
        Unit = runBlocking {
        val committed = WowJson.mapper.writeValueAsString(resultOf(ref))
        peer.reply(
            Reply.events(
                "id: 0\ndata: $accepted\n\n",
                "id: 1\nevent: committed\ndata: $committed\n\n",
                END,
            ),
        )
        stream().toList().map { it.hop.stage }.assert().containsExactly(Stage.COMMITTED)

        peer.taken.clear()
        peer.reply(Reply.events("data: $accepted\n\n", END))
        val emptyFailure = caught<WowProblemException> { stream().toList() }
        emptyFailure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        emptyFailure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
        emptyFailure.requestId.assert().isEqualTo(peer.taken.single().headers["Wow-Request-Id"])

        peer.reply(Reply.json(resultOf(ref)))
        stream().toList().map { it.hop.stage }.assert().containsExactly(Stage.COMMITTED)
    }

    @Test
    fun `a stream that ends complete without a result should leave the outcome unknown`() {
        mapOf(
            "alone" to emptyList<String>(),
            "after an unnamed event" to listOf("data: $accepted\n\n"),
            "after events it does not know" to listOf(
                "event: progress\ndata: {\"done\":1}\n\n",
                "event: notice\ndata: $accepted\n\n",
            ),
        ).forEach { (name, events) ->
            peer.taken.clear()
            peer.reply(Reply.events(*(events + END).toTypedArray()))
            val emitted = mutableListOf<CommandResult>()
            val failure = caught<WowProblemException> { runBlocking { stream().toList(emitted) } }
            emitted.assert().describedAs(name).isEmpty()
            failure.code.assert().describedAs(name).isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            failure.retry.assert().describedAs(name).isEqualTo(RetryAdvice.SAME_REQUEST)
            failure.requestId.assert().describedAs(name)
                .isEqualTo(peer.taken.single().headers["Wow-Request-Id"])
            failure.message.assert().describedAs(name).contains("ended without a result")
        }
    }

    @Test
    fun `an end of another reason than complete should leave the outcome unknown, after the results it followed`() {
        listOf(
            """{"reason":"handed-over","resumable":false}""" to "handed-over",
            """{"resumable":false}""" to "none",
            "not json" to "none",
        ).forEach { (end, reason) ->
            peer.reply(Reply.events("id: 0\nevent: accepted\ndata: $accepted\n\n", "event: end\ndata: $end\n\n"))
            val emitted = mutableListOf<CommandResult>()
            val failure = caught<WowProblemException> { runBlocking { stream().toList(emitted) } }
            emitted.map { it.hop.stage }.assert().describedAs(end).containsExactly(Stage.ACCEPTED)
            failure.code.assert().describedAs(end).isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            failure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
            failure.message.assert().contains("ended for a reason this client does not know ($reason)")
        }
    }

    @Test
    fun `a stream of a command the client sent again should stay unknown where a result says only of itself`() {
        // The client sent it again before the stream's head, which its caller cannot know (#10749).
        val unknown = Reply.problem(503, mapOf("code" to FrameworkCodes.COMMAND_UNKNOWN), "0")
        val refused = CommandResult.Status.REJECTED
        val failed = CommandResult.Status.FAILED
        val taken = resultOf(ref, hop = Hop.accepted("mail"))
        val late = ErrorInfo(FrameworkCodes.WAIT_TIMEOUT, "No.")
        // Each with how many of its results are emitted: the one that says only of itself is not, the flow fails there.
        listOf(
            listOf(resultOf(ref, refused, ErrorInfo(FrameworkCodes.COMMAND_INVALID, "No."), Hop.accepted("mail"))) to 0,
            listOf(taken, resultOf(ref, failed, ErrorInfo(FrameworkCodes.COMMAND_BUSY, "No."))) to 1,
            emptyList<CommandResult>() to 0,
            // It tells what came of the command, or that this attempt may have committed too: the end, as of `wait`.
            listOf(taken, resultOf(ref, refused, ErrorInfo("mail.box.full", "No."))) to null,
            listOf(taken, resultOf(ref, failed, late, Hop.accepted("mail"))) to null,
            listOf(resultOf(ref, failed, late)) to null,
            listOf(taken, resultOf(ref), resultOf(ref, failed, late)) to null,
            // Told as the duplicate it is, before a store went out of reach.
            listOf(resultOf(ref), resultOf(ref, failed, ErrorInfo(FrameworkCodes.STORAGE_UNAVAILABLE, "No."))) to null,
            // A plan that waits for no more than acceptance.
            listOf(taken) to null,
        ).forEach { (results, failsAfter) ->
            val events = results.map { result ->
                "event: ${result.hop.stage.name.lowercase()}\ndata: ${WowJson.mapper.writeValueAsString(result)}\n\n"
            } + END
            // Sent once: an empty stream leaves the outcome unknown; otherwise its last result is the end.
            peer.reply(Reply.events(*events.toTypedArray()))
            if (results.isEmpty()) {
                val firstFailure = caught<WowProblemException> { runBlocking { stream().toList() } }
                firstFailure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
                firstFailure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
            } else {
                runBlocking { stream().toList() }.assert().hasSize(results.size)
            }
            peer.reply(unknown, Reply.events(*events.toTypedArray()))
            val emitted = mutableListOf<CommandResult>()
            val failure = runCatching { runBlocking { stream().toList(emitted) } }.exceptionOrNull()
            emitted.assert().describedAs(events.joinToString("")).hasSize(failsAfter ?: results.size)
            (failure as WowProblemException?)?.code.assert().describedAs(events.joinToString(""))
                .isEqualTo(FrameworkCodes.COMMAND_UNKNOWN.takeIf { failsAfter != null })
        }
    }

    private companion object {
        const val END = "event: end\ndata: {\"reason\":\"complete\",\"resumable\":false}\n\n"
    }
}
