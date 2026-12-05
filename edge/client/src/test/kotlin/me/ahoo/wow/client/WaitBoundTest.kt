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
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.wire.WaitHeader
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.manifest.CommandIndex
import me.ahoo.wow.spi.call.OutgoingCall
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.http.HttpTimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A command or a call to a peer waits for its answer no longer than the peer can take to give it: its wait, which it
 * states as `Wow-Wait-Timeout`, and the answer's grace. The transport's timeout (`wow.peer.timeout`, 30 seconds by
 * default) bounds what has no wait. A peer gone without closing its connections (a pod deleted by force) costs a
 * request that much, not the transport's timeout (#6517).
 *
 * The peer here takes each request and never answers it ([Reply.HELD]): nothing ends a request but the client's bound,
 * so the time it took is that bound, at least, and far less than the transport's 30 seconds.
 */
class WaitBoundTest {
    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private val ref = BOX.ref("t1", "box-1")

    private val contracts = contractOf(BOX, HttpCommandClientTest.DeliverItems::class.java)

    /** A saga's caller of the peer, with the transport's [timeout] (`wow.peer.timeout`), reading time at [NOW]. */
    private fun caller(
        timeout: Duration = PEER_TIMEOUT,
        timeouts: Map<String, Duration> = emptyMap(),
        defaultWait: Duration = WaitPlan.DEFAULT_TIMEOUT,
    ) =
        HttpCommandCaller(
            HttpTransport(
                EndpointResolver.of(emptyMap(), mapOf("mail" to peer.base)),
                ClientMode.Service("basket-service"),
                HttpCommandCaller.client(),
                timeout,
                RetryPolicy.NONE,
                timeouts,
            ),
            CommandIndex(contracts.map { it.manifest }),
            clock = { NOW },
            defaultWait = defaultWait,
        )

    /** A saga's call of the box, going on with a wait that ends [left] after [NOW], or with none. */
    private fun call(left: Duration? = null): OutgoingCall {
        val command = Command(
            "c-1",
            "r-1",
            ref,
            HttpCommandClientTest.DeliverItems(emptyList()),
            causation = Causation("root", "root"),
        )
        val origin = Origin("basket-service", "node-1", "127.0.0.1:1")
        val wait = left?.let { WaitContext("w-1", origin, emptyList(), NOW + it.inWholeMilliseconds) }
        return OutgoingCall("mail.box.DeliverItems", command, wait)
    }

    private inline fun timed(block: () -> Unit): Duration {
        val started = TimeSource.Monotonic.markNow()
        block()
        return started.elapsedNow()
    }

    @Test
    fun `a saga's call to a peer that never answers ends at its wait and the grace, not the transport's timeout`() {
        peer.reply(Reply.HELD)
        val elapsed = timed {
            caught<WowProblemException> {
                runBlocking { caller(defaultWait = 300.milliseconds).call(call(left = 100.milliseconds)) }
            }.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        }
        // The client's bound, the caller's 300 ms (longer than the wait's 100 ms left) and the grace, ended it.
        elapsed.assert().isGreaterThanOrEqualTo(300.milliseconds + HttpCommandCaller.ANSWER_GRACE)
        elapsed.assert().isLessThan(PEER_TIMEOUT / 3)
        // It told the peer: the peer's wait ends where the caller's does.
        peer.taken.single().headers[WowHeaders.WAIT_TIMEOUT].assert().isEqualTo("300ms")
    }

    @Test
    fun `a call with no wait of its own is bounded by the default wait, at most its context's timeout`() {
        // A caller of no node states the default wait, WaitPlan.DEFAULT_TIMEOUT, and the grace: not the transport's
        // 30 seconds.
        val defaulted = caller().requestOf(call())
        defaulted.headers[WowHeaders.WAIT_TIMEOUT].assert().isEqualTo("10s")
        defaulted.timeout.assert().isEqualTo(10.seconds + HttpCommandCaller.ANSWER_GRACE)
        // The calling node's own default wait, which the host gives its caller (wow.wait.default-timeout).
        caller(defaultWait = 30.seconds).requestOf(call()).headers[WowHeaders.WAIT_TIMEOUT].assert().isEqualTo("30s")
        // A context given a shorter timeout keeps it, its wait too.
        val short = caller(timeouts = mapOf("mail" to 500.milliseconds)).requestOf(call())
        short.headers[WowHeaders.WAIT_TIMEOUT].assert().isEqualTo("500ms")
        short.timeout.assert().isEqualTo(500.milliseconds + HttpCommandCaller.ANSWER_GRACE)
    }

    /**
     * #7787: a saga's call is the saga's own work, so its bound is the caller's default wait; a waiter upstream with
     * more time left lengthens it, one with less or none does not shorten it, and the context's timeout caps it.
     */
    @Test
    fun `a call should state the caller's default wait, or the longer wait its waiter has left, at most the cap`() {
        val rows = listOf(
            "a waiter with less left than the default" to (caller().requestOf(call(left = 3.seconds)) to "10s"),
            "a waiter whose wait ran out" to (caller().requestOf(call(left = (-5).seconds)) to "10s"),
            "a waiter with more left than the default" to (caller().requestOf(call(left = 20.seconds)) to "20s"),
            "no waiter" to (caller().requestOf(call()) to "10s"),
            "a waiter with more left than the cap" to
                (caller(timeouts = mapOf("mail" to 15.seconds)).requestOf(call(left = 20.seconds)) to "15s"),
        )
        rows.map { (name, row) -> name to row.first.headers[WowHeaders.WAIT_TIMEOUT] }
            .assert().isEqualTo(rows.map { (name, row) -> name to row.second })
        rows.map { (name, row) -> name to row.first.timeout }
            .assert().isEqualTo(
                rows.map { (name, row) ->
                    name to WaitHeader.parseTimeout(row.second) + HttpCommandCaller.ANSWER_GRACE
                },
            )
    }

    /**
     * #7787's scenario: a command slower than what its waiter has left, and than the grace after it, answers its
     * result, as it does with no waiter, where the call gave up before (`wow.command.unknown`).
     */
    @Test
    fun `a call whose waiter has little or no time left should still take the answer within the caller's default`() {
        val slow = Reply(
            200,
            mapOf("Content-Type" to "application/json"),
            WowJson.mapper.writeValueAsBytes(resultOf(ref)),
            afterMillis = (HttpCommandCaller.ANSWER_GRACE + 500.milliseconds).inWholeMilliseconds,
        )
        peer.reply(slow)
        val caller = caller(defaultWait = 5.seconds)
        listOf(100.milliseconds, (-5).seconds).map { left ->
            left to runBlocking { caller.call(call(left = left)) }.status
        }.assert().containsExactly(
            100.milliseconds to CommandResult.Status.SUCCEEDED,
            (-5).seconds to CommandResult.Status.SUCCEEDED,
        )
        peer.taken.map { it.headers[WowHeaders.WAIT_TIMEOUT] }.assert().containsExactly("5s", "5s")
    }

    @Test
    fun `a call answered with a FAILED result keeps its Retry-After for the subscription's backoff`() {
        val timedOut = resultOf(
            ref,
            CommandResult.Status.FAILED,
            ErrorInfo(FrameworkCodes.WAIT_TIMEOUT, "The wait ran out."),
            hop = Hop.accepted("mail"),
        )
        peer.reply(
            Reply.problem(
                504,
                mapOf("code" to FrameworkCodes.WAIT_TIMEOUT, "retry" to "same-request", "result" to timedOut),
                retryAfter = "1",
            ),
        )
        val failure = caught<WowProblemException> { runBlocking { caller().call(call()) } }
        failure.code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
        failure.result!!.status.assert().isEqualTo(CommandResult.Status.FAILED)
        // The backoff waits at least the second the target asked for, not the backpressure's first tenth.
        FailureClassification.retryAfterOf(IllegalStateException("handler", failure)).assert().isEqualTo(1.seconds)
    }

    @Test
    fun `a client's command to a peer that never answers ends at its wait and the grace`() {
        peer.reply(Reply.HELD)
        val client = WowClient.builder()
            .endpoints(EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)))
            .service("reader-service")
            .contracts(contracts)
            .retry(RetryPolicy.of(maxAttempts = 1, backoff = 1.milliseconds))
            .build()
        val request = CommandRequest.builder(ref, HttpCommandClientTest.DeliverItems(emptyList()))
            .timeout(300.milliseconds)
            .build()
        val elapsed = timed {
            caught<WowProblemException> { runBlocking { client.commands.wait(request) } }
                .code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        }
        elapsed.assert().isGreaterThanOrEqualTo(300.milliseconds)
        elapsed.assert().isLessThan(PEER_TIMEOUT / 3)
        peer.taken.single().headers[WowHeaders.WAIT_TIMEOUT].assert().isEqualTo("300ms")
    }

    @Test
    fun `a client's command whose answer stops after its head ends at its wait and the grace`() {
        // The head and one byte of the body, then nothing: a node gone mid-answer without closing the connection. The
        // JDK's own timeout ends at the head, so only the client's bound of the whole answer ends it (#6807).
        peer.reply(
            Reply(200, mapOf("Content-Type" to "application/json"), chunks = listOf("{"), holdAfterChunks = true),
        )
        val client = WowClient.builder()
            .endpoints(EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)))
            .service("reader-service")
            .contracts(contracts)
            .retry(RetryPolicy.of(maxAttempts = 1, backoff = 1.milliseconds))
            .build()
        val request = CommandRequest.builder(ref, HttpCommandClientTest.DeliverItems(emptyList()))
            .timeout(300.milliseconds)
            .build()
        val elapsed = timed {
            val failure = runBlocking {
                withTimeoutOrNull(PEER_TIMEOUT / 3) {
                    runCatching { client.commands.wait(request) }.exceptionOrNull()
                }
            }
            failure.assert().isInstanceOf(WowProblemException::class.java)
            (failure as WowProblemException).code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        }
        elapsed.assert().isGreaterThanOrEqualTo(300.milliseconds)
        elapsed.assert().isLessThan(PEER_TIMEOUT / 3)
    }

    /** A transport of the peer whose timeout (`wow.peer.timeout`) is [BOUND]. */
    private fun transport() = HttpTransport(
        EndpointResolver.of(emptyMap(), mapOf("mail" to peer.base)),
        ClientMode.Service("basket-service"),
        HttpCommandCaller.client(),
        BOUND,
        RetryPolicy.NONE,
    )

    private fun request(timeout: Duration? = null) =
        PeerRequest("mail", "/mail/box/x", Caller.ANONYMOUS, null, body = "{}".toByteArray(), timeout = timeout)

    @Test
    fun `an answer that stops after its head ends at the request's bound, a command's and a query's`() {
        peer.reply(
            Reply(200, mapOf("Content-Type" to "application/json"), chunks = listOf("{"), holdAfterChunks = true),
        )
        val transport = transport()
        mapOf(
            Exchange.COMMAND to FrameworkCodes.COMMAND_UNKNOWN,
            Exchange.QUERY to FrameworkCodes.QUERY_TIMEOUT,
        ).forEach { (kind, code) ->
            val elapsed = timed {
                val answer = runBlocking { withTimeoutOrNull(PEER_TIMEOUT / 3) { transport.exchange(request(), kind) } }
                answer.assert().describedAs("the answer of a %s", kind).isInstanceOf(Answer.Problem::class.java)
                (answer as Answer.Problem).problem.code.assert().isEqualTo(code)
            }
            elapsed.assert().isGreaterThanOrEqualTo(BOUND)
            elapsed.assert().isLessThan(PEER_TIMEOUT / 3)
        }
    }

    @Test
    fun `a command's event stream that stops after its head fails at what is left of its bound`() {
        peer.reply(Reply.events("id: 0\nevent: accepted\ndata: {}\n\n").withHoldAfterChunks())
        val elapsed = timed {
            val failure = runBlocking {
                val lines = (transport().stream(request(timeout = BOUND), Exchange.COMMAND) as Answer.Ok).value
                withTimeoutOrNull(PEER_TIMEOUT / 3) { runCatching { lines.toList() }.exceptionOrNull() }
            }
            failure.assert().isInstanceOf(HttpTimeoutException::class.java)
        }
        elapsed.assert().isGreaterThanOrEqualTo(BOUND)
        elapsed.assert().isLessThan(PEER_TIMEOUT / 3)
    }

    @Test
    fun `a query's streamed list, which resumes from its position, is not cut at the transport's timeout`() {
        peer.reply(Reply.events("id: 0\ndata: {}\n\n").withHoldAfterChunks())
        val failure = runBlocking {
            val lines = (transport().stream(request(), Exchange.QUERY) as Answer.Ok).value
            // Read past the bound: nothing but this read's own end stops it.
            withTimeoutOrNull(BOUND * 3) { runCatching { lines.toList() }.exceptionOrNull() }
        }
        failure.assert().isNull()
    }

    private companion object {
        /** The transport's timeout, `wow.peer.timeout`'s default. */
        val PEER_TIMEOUT = 30.seconds

        const val NOW = 1_000_000L

        /** A bound short enough for a test to pass it. */
        val BOUND = 300.milliseconds

        fun Reply.withHoldAfterChunks() = Reply(status, headers, body, chunks, abort, hold, holdAfterChunks = true)
    }
}
