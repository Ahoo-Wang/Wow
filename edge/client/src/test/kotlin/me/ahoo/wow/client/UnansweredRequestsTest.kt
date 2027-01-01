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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.spi.call.OutgoingCall
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.http.HttpTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A request sent and not answered, its connection lost in the answer's body: the problem its kind gives it, retried
 * as an answered problem is, as the retry policy says.
 */
class UnansweredRequestsTest {
    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private val ref = BOX.ref("t1", "box-1")

    /** An answer cut in its body: its status and headers sent, one byte of the body, then the connection closed. */
    private val cut = Reply(200, mapOf("Content-Type" to "application/json"), chunks = listOf("{"), abort = true)

    /**
     * Answers that say nothing of an earlier attempt: a gateway's, its own code or a page, a peer's status passed on, and
     * a route's that threw; and a service's before it looks for the request id, without a result or with one at
     * `ACCEPTED`, whatever its status (#10749). `settled-commands.json` is the whole table.
     */
    private val saysNothing = listOf(
        Reply.problem(400, mapOf("code" to "Request.Invalid")),
        Reply.problem(409, mapOf("status" to 409, "code" to "CONFLICT", "message" to "x")),
        Reply(404, mapOf("Content-Type" to "text/html"), "<html>Not Found</html>".toByteArray()),
        Reply.problem(500, mapOf("type" to "about:blank", "status" to 500, "retry" to "none")),
        Reply.problem(404, mapOf("code" to "http.404", "retry" to "none")),
        Reply.problem(401, mapOf("code" to FrameworkCodes.AUTH_UNAUTHENTICATED)),
        Reply.problem(403, mapOf("code" to "gate.closed", "retry" to "none")),
        Reply.problem(400, mapOf("code" to FrameworkCodes.COMMAND_MALFORMED)),
        refused(403, FrameworkCodes.AUTH_FORBIDDEN, Hop.accepted("mail")),
        refused(400, FrameworkCodes.COMMAND_INVALID, Hop.accepted("mail")),
        refused(422, "gate.closed", Hop.accepted("mail")),
    )

    /** The command's rejection at [hop] with [code], answered as [status]. */
    private fun refused(status: Int, code: String, hop: Hop = Hop.committed("mail")): Reply {
        val result = resultOf(BOX.ref("t1", "box-1"), CommandResult.Status.REJECTED, ErrorInfo(code, "No."), hop)
        return Reply.problem(status, mapOf("code" to code, "result" to result))
    }

    /** First answers that leave the outcome unknown, each with the code the call ends with when nothing settles it. */
    private val leavesOpen = listOf(
        cut to FrameworkCodes.COMMAND_UNKNOWN,
        Reply.problem(503, mapOf("code" to FrameworkCodes.COMMAND_UNKNOWN), "0") to FrameworkCodes.COMMAND_UNKNOWN,
        Reply(503, mapOf("Content-Type" to "text/html", "Retry-After" to "0"), "<html/>".toByteArray()) to "http.503",
    )

    private fun client(
        attempts: Int,
        endpoints: EndpointResolver = EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
        mode: ClientMode = ClientMode.Service("reader-service"),
    ) = WowClient.open(
        mode,
        endpoints,
        WowClientOptions(retry = RetryPolicy.of(maxAttempts = attempts, backoff = 1.milliseconds)),
        contracts = contractOf(BOX, HttpCommandClientTest.DeliverItems::class.java),
    )

    private fun deliver() = CommandRequest.to(ref, HttpCommandClientTest.DeliverItems(emptyList()))

    @Test
    fun `a command whose answer was cut should be sent again with its request id`(): Unit = runBlocking {
        peer.reply(cut, Reply.json(resultOf(ref)))
        client(attempts = 2).commands.wait(deliver()).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        peer.taken.assert().hasSize(2)
        peer.taken.map { it.headers["Wow-Request-Id"] }.distinct().assert().hasSize(1)
    }

    @Test
    fun `a command cut on every attempt should fail as unknown once the policy's attempts are spent`() {
        peer.reply(cut)
        caught<WowProblemException> { runBlocking { client(attempts = 2).commands.wait(deliver()) } }
            .code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        peer.taken.assert().hasSize(2)
    }

    @Test
    fun `a command whose outcome is unknown should stay unknown when its retry finds no node to connect to`() {
        withRefusingPort { refusing ->
            val gone = URI.create("http://127.0.0.1:$refusing")
            leavesOpen.forEach { (first, code) ->
                // The first lookup lists the node that left the outcome unknown; the next, a node gone since.
                val lookups = AtomicInteger()
                val resolver = object : EndpointResolver {
                    override suspend fun resolve(context: String, port: Port): URI? = null

                    override suspend fun resolveAll(context: String, port: Port): List<URI> =
                        listOf(if (lookups.getAndIncrement() == 0) peer.base else gone)

                    override suspend fun reaches(context: String, port: Port): Boolean = true
                }
                peer.taken.clear()
                peer.reply(first)
                val failure = caught<WowProblemException> {
                    runBlocking { client(attempts = 2, endpoints = resolver).commands.wait(deliver()) }
                }
                peer.taken.assert().hasSize(1)
                lookups.get().assert().isEqualTo(2)
                // The command was taken: whether it committed is unknown, and a retry keeps its request id, not
                // `wow.peer.unavailable`'s new request, which could commit it twice (#6806, #10682).
                failure.code.assert().isEqualTo(code)
                failure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
            }
        }
    }

    /** Sends one command by [call], `wait`, `send` or `stream`. */
    private suspend fun CommandClient.sendBy(call: String): Any = when (call) {
        "wait" -> wait(deliver())
        "send" -> send(deliver())
        else -> stream(deliver()).toList()
    }

    @Test
    fun `a command whose outcome is unknown should stay unknown when its context is no longer reached`() {
        val cases = leavesOpen.flatMap { first -> listOf("wait", "send", "stream").map { first to it } }
        // Each at a peer of its own, at once: the one that was cut waits a second before its retry.
        runBlocking(Dispatchers.IO) {
            cases.map { (first, call) ->
                async {
                    FakePeer().reply(first.first).use { node ->
                        val lookups = AtomicInteger()
                        val gone = EndpointResolver { _, _ -> node.base.takeIf { lookups.getAndIncrement() == 0 } }
                        val commands =
                            client(attempts = 2, endpoints = gone, mode = ClientMode.User(UserCredential.NONE)).commands
                        val failure = caught<WowProblemException> { commands.sendBy(call) }
                        val label = "${first.second}, $call"
                        failure.code.assert().describedAs(label).isEqualTo(first.second)
                        failure.retry.assert().describedAs(label).isEqualTo(RetryAdvice.SAME_REQUEST)
                        failure.requestId.assert().describedAs(label)
                            .isEqualTo(node.taken.single().headers["Wow-Request-Id"])
                        failure.suppressed.single().assert().describedAs(label)
                            .isInstanceOf(Misuse.State::class.java)
                    }
                }
            }.awaitAll()
        }
    }

    @Test
    fun `a context the first lookup does not reach should stay the code's mistake, with nothing sent`() {
        val nowhere = EndpointResolver { _, _ -> null }
        listOf("wait", "send", "stream").forEach { call ->
            val commands =
                client(attempts = 2, endpoints = nowhere, mode = ClientMode.User(UserCredential.NONE)).commands
            caught<Misuse.State> { runBlocking { commands.sendBy(call) } }
                .message.assert().describedAs(call).contains("No URL calls context mail")
        }
        peer.taken.assert().isEmpty()
    }

    @Test
    fun `an unknown outcome should stay unknown when the retry is answered only that it was not taken`() {
        // Refused before handling on every target, a node stopping, with no attempt left; and a new request's problem.
        val notTaken = listOf(
            Reply.problem(503, mapOf("code" to FrameworkCodes.NODE_CLOSING), retryAfter = "0"),
            Reply.problem(503, mapOf("code" to FrameworkCodes.AUTH_UNAVAILABLE), retryAfter = "0"),
            Reply.problem(404, mapOf("code" to FrameworkCodes.ROUTE_NOT_FOUND), retryAfter = "0"),
        ) + saysNothing
        leavesOpen.flatMap { first -> notTaken.map { first to it } }.forEach { (first, reply) ->
            peer.taken.clear()
            peer.reply(first.first, reply)
            val failure = caught<WowProblemException> { runBlocking { client(attempts = 2).commands.wait(deliver()) } }
            peer.taken.assert().hasSize(2)
            // Not "nothing was done, send a new request": the first attempt was taken and may have committed (#6806).
            failure.code.assert().describedAs("then %s", reply.body.decodeToString()).isEqualTo(first.second)
            failure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
        }
    }

    @Test
    fun `an outcome a peer left unknown should stay so when the retry is not answered by the service (#10541)`() {
        // Answered, not cut: the first attempt may have committed all the same.
        val unknown = Reply.problem(503, mapOf("code" to FrameworkCodes.COMMAND_UNKNOWN), retryAfter = "0")
        saysNothing.forEach { reply ->
            peer.taken.clear()
            peer.reply(unknown, reply)
            val failure = caught<WowProblemException> { runBlocking { client(attempts = 2).commands.wait(deliver()) } }
            peer.taken.assert().hasSize(2)
            failure.code.assert().describedAs("after a 503, %s", reply.body.decodeToString())
                .isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            failure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
        }
    }

    @Test
    fun `an unknown outcome should stay unknown when the retry is answered that it committed nothing itself`() {
        // Each asks for the same request id again, and speaks of its own attempt alone.
        val nothingCommitted = listOf(
            Reply.problem(429, mapOf("code" to FrameworkCodes.COMMAND_BUSY), "0"),
            Reply.problem(429, mapOf("code" to "RATE_LIMITED"), "0"),
            Reply.problem(503, mapOf("code" to FrameworkCodes.STORAGE_UNAVAILABLE), "0"),
            Reply.problem(409, mapOf("code" to FrameworkCodes.COMMAND_CONTENDED), "0"),
        )
        val unknown = Reply.problem(503, mapOf("code" to FrameworkCodes.COMMAND_UNKNOWN), "0")
        listOf(cut, unknown).flatMap { first -> nothingCommitted.map { first to it } }.forEach { (first, reply) ->
            peer.taken.clear()
            peer.reply(first, reply)
            val failure = caught<WowProblemException> { runBlocking { client(attempts = 2).commands.wait(deliver()) } }
            peer.taken.assert().hasSize(2)
            failure.code.assert().describedAs("then %s", reply.body.decodeToString())
                .isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            failure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
        }
    }

    @Test
    fun `an outcome should be unknown once an attempt may have committed, whichever it was (#10749)`() {
        val unreachable = Reply.problem(503, mapOf("code" to FrameworkCodes.STORAGE_UNAVAILABLE), "0")
        val contended = Reply.problem(409, mapOf("code" to FrameworkCodes.COMMAND_CONTENDED), "0")
        val busy = Reply.problem(429, mapOf("code" to FrameworkCodes.COMMAND_BUSY), "0")
        val unknown = Reply.problem(503, mapOf("code" to FrameworkCodes.COMMAND_UNKNOWN), "0")
        val bare = Reply(503, mapOf("Content-Type" to "text/html", "Retry-After" to "0"), "<html/>".toByteArray())
        listOf(
            // The first committed nothing: what the gateway answered the last is the end, as it leaves that one open.
            listOf(unreachable, Reply.problem(502, mapOf("code" to "BAD_GATEWAY"))) to "http.502",
            listOf(contended, Reply.problem(504, emptyMap())) to "http.504",
            // The second may have committed, and the last says nothing of it.
            listOf(unreachable, unknown, unreachable) to FrameworkCodes.COMMAND_UNKNOWN,
            listOf(contended, unknown, busy) to FrameworkCodes.COMMAND_UNKNOWN,
            listOf(unreachable, bare, busy) to "http.503",
        ).forEach { (replies, code) ->
            peer.taken.clear()
            peer.reply(*replies.toTypedArray())
            val failure = caught<WowProblemException> {
                runBlocking { client(attempts = replies.size).commands.wait(deliver()) }
            }
            peer.taken.assert().hasSize(replies.size)
            failure.code.assert().describedAs(replies.joinToString { it.body.decodeToString() }).isEqualTo(code)
            failure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
        }
    }

    @Test
    fun `an unknown outcome should end as the retry's answer when that leaves it unknown itself`() {
        peer.reply(cut, Reply.problem(504, mapOf("code" to FrameworkCodes.WAIT_TIMEOUT)))
        caught<WowProblemException> { runBlocking { client(attempts = 2).commands.wait(deliver()) } }
            .code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
        peer.taken.assert().hasSize(2)
    }

    @Test
    fun `a refusal at admission after an attempt that committed nothing should end the request with its violations`() {
        // The node's own 429, and one without a Wow code: a gateway's or CoSec's, which never reached the service.
        val nothingCommitted = listOf(
            Reply.problem(429, mapOf("code" to FrameworkCodes.COMMAND_BUSY), "0"),
            Reply.problem(429, mapOf("code" to "RATE_LIMITED"), "0"),
            Reply.problem(503, mapOf("code" to FrameworkCodes.STORAGE_UNAVAILABLE), "0"),
            Reply.problem(409, mapOf("code" to FrameworkCodes.COMMAND_CONTENDED), "0"),
        )
        val violation = Violation("items", "size", "is too long")
        val error = ErrorInfo(FrameworkCodes.COMMAND_INVALID, "Not valid.", listOf(violation))
        val result = resultOf(ref, CommandResult.Status.REJECTED, error, Hop.accepted("mail"))
        val invalid = Reply.problem(400, mapOf("code" to FrameworkCodes.COMMAND_INVALID, "result" to result))
        nothingCommitted.forEach { reply ->
            peer.taken.clear()
            peer.reply(reply, invalid)
            caught<CommandRejectedException> { runBlocking { client(attempts = 2).commands.wait(deliver()) } }
                .violations.assert().describedAs(reply.body.decodeToString()).containsExactly(violation)
            peer.taken.assert().hasSize(2)
            // An attempt that may have committed before it leaves the outcome unknown all the same.
            peer.reply(cut, reply, invalid)
            caught<WowProblemException> { runBlocking { client(attempts = 3).commands.wait(deliver()) } }
                .code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        }
    }

    @Test
    fun `an unknown outcome should end as the retry's rejection where the command was handled, a 403 too (#10749)`() {
        // Told past the lookup of the request id, or of the request id itself: the first attempt did not commit.
        listOf(
            refused(409, FrameworkCodes.COMMAND_REFUSED),
            refused(422, "mail.box.full"),
            refused(403, FrameworkCodes.AGGREGATE_FORBIDDEN),
            refused(409, FrameworkCodes.COMMAND_REQUEST_VOIDED, Hop.accepted("mail")),
        ).forEach { reply ->
            peer.taken.clear()
            peer.reply(cut, reply)
            caught<CommandRejectedException> { runBlocking { client(attempts = 2).commands.wait(deliver()) } }
            peer.taken.assert().describedAs(reply.body.decodeToString()).hasSize(2)
        }
    }

    @Test
    fun `whatever ends a command, its exception should name the request id it was sent with, not its result's (#10682)`() {
        // What failed is a command a saga derived, so the result holds that one's request id.
        val derived = listOf(CommandResult.Status.FAILED, CommandResult.Status.REJECTED).map { status ->
            resultOf(ref, status, ErrorInfo("mail.no", "No."), commandId = "c-2", requestId = "wow:derived")
        }
        val (_, open) = leavesOpen.map { it.first }
        val unread = Reply.problem(403, mapOf("code" to FrameworkCodes.AUTH_FORBIDDEN))

        /** A whole result whose [member] a later release writes as [later]. */
        fun newer(member: String, later: String): Reply {
            val result = WowJson.mapper.writeValueAsString(resultOf(ref))
            result.assert().contains(member)
            return Reply(200, mapOf("Content-Type" to "application/json"), result.replace(member, later).toByteArray())
        }
        val answers = mapOf(
            "cut on every attempt" to listOf(cut),
            "left unknown by the attempt before" to listOf(open, unread),
            "no result" to listOf(Reply.json("none")),
            "a result of a later format" to listOf(newer("\"format\":1", "\"format\":2")),
        )
        val results = mapOf(
            "a problem of a derived command" to listOf(Reply.problem(500, mapOf("result" to derived[0]))),
            "a derived command's rejection" to listOf(Reply.problem(422, mapOf("result" to derived[1]))),
            "a rejection answered 200" to listOf(Reply.json(derived[1])),
            "a status of a later release" to listOf(newer("\"succeeded\"", "\"deferred\"")),
        )
        val accepted = eventOf(resultOf(ref, hop = Hop.accepted("mail")))
        val refused = resultOf(ref, CommandResult.Status.REJECTED, ErrorInfo("mail.no", "No."), Hop.accepted("mail"))
        val end = "event: end\ndata: {\"reason\":\"complete\"}\n\n"
        val streams = mapOf(
            "lost after its head" to listOf(Reply.cut(accepted)),
            "ended without its end" to listOf(Reply.events(accepted)),
            "ended for another reason" to listOf(Reply.events("event: end\ndata: {}\n\n")),
            "an event without a result" to listOf(Reply.events("event: committed\ndata: {}\n\n")),
            "told only of its own attempt" to listOf(open, Reply.events(eventOf(refused), end)),
            "told nothing" to listOf(open, Reply.events(end)),
        )
        val service = client(attempts = 2).commands
        val user = client(attempts = 2, mode = ClientMode.User(UserCredential.NONE)).commands

        /** The rows of [replies] whose exception names another request id than the peer took, or none. */
        fun wrong(client: CommandClient, call: String, replies: Map<String, List<Reply>>): List<String> =
            replies.mapNotNull { (what, answered) ->
                peer.taken.clear()
                peer.reply(*answered.toTypedArray())
                val failure = runCatching {
                    runBlocking {
                        when (call) {
                            "wait" -> client.wait(deliver())
                            "send" -> client.send(deliver())
                            else -> client.stream(deliver()).toList()
                        }
                    }
                }.exceptionOrNull()
                val named = (failure as? WowProblemException)?.requestId
                    ?: (failure as? CommandRejectedException)?.requestId
                val sent = peer.taken.map { it.headers["Wow-Request-Id"] }.distinct().single()
                "$call, $what: $named, not $sent".takeIf { named != sent }
            }
        val wrong = listOf(service, user).flatMap { client ->
            wrong(client, "wait", answers + results) + wrong(client, "send", answers + results) +
                wrong(client, "stream", answers)
        }
        (wrong + wrong(user, "stream", streams)).assert().isEmpty()
    }

    private fun eventOf(result: CommandResult): String =
        "event: ${result.hop.stage.name.lowercase()}\ndata: ${WowJson.mapper.writeValueAsString(result)}\n\n"

    @Test
    fun `a query whose answer was cut should be asked again`(): Unit = runBlocking {
        val record = mapOf(
            "tenantId" to "t1",
            "aggregateId" to "box-1",
            "version" to 1,
            "deleted" to false,
            "firstEventTime" to 1,
            "lastEventTime" to 2,
            "state" to mapOf("items" to 1),
        )
        peer.reply(cut, Reply.json(mapOf("list" to listOf(record), "limited" to false)))
        client(attempts = 2).queries.of(Caller.of(tenantId = "t1")).snapshots(BOX).list(ListQuery(MatchAllFilter))
            .toList().map { it.ref.id }.assert().containsExactly("box-1")
        peer.taken.assert().hasSize(2)
    }

    @Test
    fun `a query should end as its last answer, whatever the attempt before it was answered`() {
        val bare = Reply(503, mapOf("Content-Type" to "text/html", "Retry-After" to "0"), "<html/>".toByteArray())
        listOf(cut, bare).forEach { first ->
            peer.reply(first, Reply.problem(400, mapOf("code" to FrameworkCodes.QUERY_INVALID)))
            val boxes = client(attempts = 2).queries.of(Caller.of(tenantId = "t1")).snapshots(BOX)
            caught<WowProblemException> { runBlocking { boxes.list(ListQuery(MatchAllFilter)).toList() } }
                .code.assert().isEqualTo(FrameworkCodes.QUERY_INVALID)
        }
    }

    @Test
    fun `a saga's call whose answer was cut should not be sent again here, its subscription retries it`() {
        peer.reply(cut, Reply.json(resultOf(ref)))
        val caller = HttpCommandCaller(
            EndpointResolver.of(emptyMap(), mapOf("mail" to peer.base)),
            "basket-service",
            HttpCommandCaller.client(),
            5.seconds,
            contracts = contractOf(BOX, HttpCommandClientTest.DeliverItems::class.java).map { it.manifest },
        )
        val command = Command(
            "c-1",
            "r-1",
            ref,
            HttpCommandClientTest.DeliverItems(emptyList()),
            causation = Causation("root", "root"),
        )
        caught<WowProblemException> { runBlocking { caller.call(OutgoingCall("mail.box.DeliverItems", command)) } }
            .code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        peer.taken.assert().hasSize(1)
    }

    @Test
    fun `a 404 route-not-found on an older node should fail over to a newer node without spending a retry (#8558)`(): Unit =
        runBlocking {
            val newer = FakePeer()
            try {
                val record = mapOf(
                    "tenantId" to "t1",
                    "aggregateId" to "box-1",
                    "version" to 1,
                    "deleted" to false,
                    "firstEventTime" to 1,
                    "lastEventTime" to 2,
                    "state" to mapOf("items" to 1),
                )
                peer.reply(Reply.problem(404, mapOf("code" to FrameworkCodes.ROUTE_NOT_FOUND), retryAfter = "1"))
                newer.reply(Reply.json(mapOf("list" to listOf(record), "limited" to false)))
                val resolver = object : EndpointResolver {
                    override suspend fun resolve(context: String, port: Port): URI? = peer.base
                    override suspend fun resolveAll(context: String, port: Port): List<URI> =
                        listOf(peer.base, newer.base)
                }
                client(attempts = 1, endpoints = resolver).queries
                    .of(Caller.of(tenantId = "t1"))
                    .snapshots(BOX)
                    .list(ListQuery(MatchAllFilter))
                    .toList()
                    .map { it.ref.id }
                    .assert()
                    .containsExactly("box-1")
                peer.taken.assert().hasSize(1)
                newer.taken.assert().hasSize(1)
            } finally {
                newer.close()
            }
        }

    @Test
    fun `a credential or resolver throwing after an open attempt keeps the open outcome with its request id and suppressed failure (#11022)`() {
        val failures: List<() -> Throwable> = listOf(
            { IllegalStateException("token renewal failed") },
            { IOException("token endpoint reset") },
            { HttpTimeoutException("token endpoint timed out") },
            { CancellationException("foreign renewal cancelled") },
            { NotImplementedError("unimplemented credential") },
            { Misuse.State("nested client misuse") },
        )
        fun assertKeepsOpen(
            firstReply: Reply,
            expectedCode: String,
            source: String,
            call: String,
            thrown: Throwable,
        ) {
            val credCalls = AtomicInteger()
            val resolverCalls = AtomicInteger()
            val credential = UserCredential {
                if (source == "credential" && credCalls.getAndIncrement() >= 1) throw thrown
                emptyMap()
            }
            val resolver = object : EndpointResolver {
                override suspend fun resolve(context: String, port: Port): URI? = null

                override suspend fun resolveAll(context: String, port: Port): List<URI> {
                    if (source == "resolver" && resolverCalls.getAndIncrement() >= 1) throw thrown
                    return listOf(peer.base)
                }

                override suspend fun reaches(context: String, port: Port): Boolean = true
            }
            peer.taken.clear()
            peer.reply(firstReply)
            val commands = client(
                attempts = 2,
                endpoints = resolver,
                mode = ClientMode.User(credential),
            ).commands
            val failure = caught<WowProblemException> {
                runBlocking {
                    when (call) {
                        "wait" -> commands.wait(deliver())
                        "send" -> commands.send(deliver())
                        else -> commands.stream(deliver()).toList()
                    }
                }
            }
            val label = "$expectedCode/$source/$call/${thrown.javaClass.simpleName}"
            val sentId = peer.taken.single().headers["Wow-Request-Id"]
            failure.code.assert().describedAs(label).isEqualTo(expectedCode)
            failure.retry.assert().describedAs(label).isEqualTo(RetryAdvice.SAME_REQUEST)
            failure.requestId.assert().describedAs(label).isEqualTo(sentId)
            failure.suppressed.single().assert().describedAs(label).isSameAs(thrown)
        }

        // Full cross product on Retry-After: 0 replies, plus cut-connection cases (1s default Retry-After).
        leavesOpen.filter { it.first !== cut }.forEach { (firstReply, expectedCode) ->
            failures.forEach { makeFailure ->
                listOf("credential", "resolver").forEach { source ->
                    listOf("wait", "send", "stream").forEach { call ->
                        assertKeepsOpen(firstReply, expectedCode, source, call, makeFailure())
                    }
                }
            }
        }
        assertKeepsOpen(cut, FrameworkCodes.COMMAND_UNKNOWN, "credential", "wait", IllegalStateException("token"))
        assertKeepsOpen(cut, FrameworkCodes.COMMAND_UNKNOWN, "credential", "wait", Misuse.State("nested misuse"))
        assertKeepsOpen(cut, FrameworkCodes.COMMAND_UNKNOWN, "resolver", "send", IllegalStateException("lookup"))
        assertKeepsOpen(cut, FrameworkCodes.COMMAND_UNKNOWN, "credential", "stream", IOException("token reset"))

        // Suppressed failures also attach when PeerProblem.exception produces a CommandRejectedException.
        val rejected = resultOf(ref, CommandResult.Status.REJECTED, ErrorInfo("box.closed", "Closed."))
        val suppressed = IllegalStateException("later failure")
        val rejection = PeerProblem(
            status = 409,
            code = "box.closed",
            detail = "Closed.",
            retry = RetryAdvice.SAME_REQUEST,
            retryAfter = null,
            result = rejected,
        ).suppressing(suppressed).exception("Deliver", "req-1")
        rejection.assert().isInstanceOf(CommandRejectedException::class.java)
        rejection.suppressed.single().assert().isSameAs(suppressed)
    }

    @Test
    fun `a credential or resolver throwing on the first attempt leaves as the same exception with nothing sent (#11022)`() {
        val failures: List<() -> Throwable> = listOf(
            { IllegalStateException("token renewal failed") },
            { IOException("token endpoint reset") },
            { HttpTimeoutException("token endpoint timed out") },
            { ConnectException("token endpoint refused") },
            { NotImplementedError("unimplemented") },
        )
        failures.forEach { makeFailure ->
            listOf("credential", "resolver").forEach { source ->
                val thrown = makeFailure()
                val credential = UserCredential {
                    if (source == "credential") throw thrown
                    emptyMap()
                }
                val resolver = object : EndpointResolver {
                    override suspend fun resolve(context: String, port: Port): URI? = null

                    override suspend fun resolveAll(context: String, port: Port): List<URI> {
                        if (source == "resolver") throw thrown
                        return listOf(peer.base)
                    }

                    override suspend fun reaches(context: String, port: Port): Boolean = true
                }
                peer.taken.clear()
                val commands = client(attempts = 2, endpoints = resolver, mode = ClientMode.User(credential)).commands
                val actual = runCatching { runBlocking { commands.wait(deliver()) } }.exceptionOrNull()
                actual.assert().describedAs("$source/${thrown.javaClass.simpleName}").isSameAs(thrown)
                peer.taken.assert().isEmpty()
            }
        }

        // A credential HttpTimeoutException on the first attempt must not silence either node in a 2-node cluster.
        val other = FakePeer()
        try {
            var shouldThrow = true
            val credential = UserCredential {
                if (shouldThrow) throw HttpTimeoutException("token endpoint timed out")
                emptyMap()
            }
            val resolver = object : EndpointResolver {
                override suspend fun resolve(context: String, port: Port): URI? = null
                override suspend fun resolveAll(context: String, port: Port): List<URI> = listOf(peer.base, other.base)
                override suspend fun reaches(context: String, port: Port): Boolean = true
            }
            peer.taken.clear()
            val commands = client(attempts = 2, endpoints = resolver, mode = ClientMode.User(credential)).commands
            runCatching { runBlocking { commands.wait(deliver()) } }
                .exceptionOrNull().assert().isInstanceOf(HttpTimeoutException::class.java)
            peer.taken.assert().isEmpty()
            other.taken.assert().isEmpty()

            shouldThrow = false
            peer.reply(Reply.json(resultOf(ref)))
            other.reply(Reply.json(resultOf(ref)))
            runBlocking {
                commands.wait(deliver()).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
                commands.wait(deliver()).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            }
            peer.taken.assert().hasSize(1)
            other.taken.assert().hasSize(1)
        } finally {
            other.close()
        }
    }

    @Test
    fun `caller cancellation, fatal errors, and query retries still propagate after an open attempt (#11022)`():
        Unit = runBlocking {
        val open503 = Reply.problem(503, mapOf("code" to FrameworkCodes.COMMAND_UNKNOWN), "0")

        // 1. Caller cancellation while second credential call is suspended propagates as cancellation.
        val secondAttempt = CompletableDeferred<Unit>()
        val credCalls = AtomicInteger()
        val suspendingCred = UserCredential {
            if (credCalls.getAndIncrement() >= 1) {
                secondAttempt.complete(Unit)
                awaitCancellation()
            }
            emptyMap()
        }
        peer.taken.clear()
        peer.reply(open503)
        val commands = client(attempts = 2, mode = ClientMode.User(suspendingCred)).commands
        var caughtProblem: Throwable? = null
        val job = launch {
            try {
                commands.wait(deliver())
            } catch (problem: WowProblemException) {
                caughtProblem = problem
            }
        }
        secondAttempt.await()
        job.cancelAndJoin()
        job.isCancelled.assert().isTrue()
        caughtProblem.assert().isNull()

        // 2. Fatal error on retry after an open attempt propagates raw.
        val fatal = OutOfMemoryError("heap")
        val fatalCalls = AtomicInteger()
        val fatalCred = UserCredential {
            if (fatalCalls.getAndIncrement() >= 1) throw fatal
            emptyMap()
        }
        peer.taken.clear()
        peer.reply(open503)
        runCatching { client(attempts = 2, mode = ClientMode.User(fatalCred)).commands.wait(deliver()) }
            .exceptionOrNull().assert().isSameAs(fatal)

        // 3. Query retry where credential throws after a retryable 503 still throws the credential failure raw.
        val queryFailure = IllegalStateException("query token failed")
        val queryCalls = AtomicInteger()
        val queryCred = UserCredential {
            if (queryCalls.getAndIncrement() >= 1) throw queryFailure
            emptyMap()
        }
        peer.taken.clear()
        peer.reply(Reply.problem(503, mapOf("code" to FrameworkCodes.STORAGE_UNAVAILABLE), "0"))
        val boxes = client(attempts = 2, mode = ClientMode.User(queryCred)).queries
            .of(Caller.of(tenantId = "t1")).snapshots(BOX)
        runCatching { boxes.list(ListQuery(MatchAllFilter)).toList() }
            .exceptionOrNull().assert().isSameAs(queryFailure)
    }

    @Test
    fun `resolver returning null on a later lookup preserves the open unknown outcome`(): Unit = runBlocking {
        val open503 = Reply.problem(503, mapOf("code" to FrameworkCodes.COMMAND_UNKNOWN), "0")
        val lookupCalls = AtomicInteger()
        val nullLater = EndpointResolver { _, _ -> if (lookupCalls.getAndIncrement() == 0) peer.base else null }
        peer.taken.clear()
        peer.reply(open503)
        val failure = caught<WowProblemException> {
            client(attempts = 2, endpoints = nullLater).commands.wait(deliver())
        }
        failure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        failure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
        failure.requestId.assert().isEqualTo(peer.taken.single().headers["Wow-Request-Id"])
        failure.suppressed.single().assert().isInstanceOf(Misuse.State::class.java)
    }
}
