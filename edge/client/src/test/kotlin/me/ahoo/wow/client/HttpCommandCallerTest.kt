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

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.manifest.CommandIndex
import me.ahoo.wow.spi.call.OutgoingCall
import me.ahoo.wow.spi.call.SourceConflictCallException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.observation.TraceContext
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import me.ahoo.wow.spi.wire.CallWires
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The client of another context's command gateway (decision D193): its request, and the answers it reads. */
class HttpCommandCallerTest {
    /** A request the fake gateway took: its path, its headers and its body. */
    data class Taken(val path: String, val headers: Map<String, String>, val body: String)

    private val taken = CopyOnWriteArrayList<Taken>()

    /** How the gateway answers: its status, its content type and its body. */
    @Volatile
    private var answer: Triple<Int, String, ByteArray> = Triple(200, "application/json", ByteArray(0))

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            exchange.use {
                taken += Taken(
                    exchange.requestURI.rawPath,
                    exchange.requestHeaders.mapValuesTo(sortedMapOf(String.CASE_INSENSITIVE_ORDER)) {
                        it.value.joinToString()
                    },
                    exchange.requestBody.readAllBytes().decodeToString(),
                )
                val (status, type, body) = answer
                exchange.responseHeaders.add("Content-Type", type)
                exchange.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
                if (body.isNotEmpty()) exchange.responseBody.write(body)
            }
        }
        start()
    }
    private val base = URI.create("http://127.0.0.1:${server.address.port}")

    @AfterEach
    fun close() {
        server.stop(0)
    }

    private val box = AggregateType("mail", "box")

    private fun call(id: String = "a b/c", expectedVersion: Int? = null): OutgoingCall {
        val ref = if (id.isEmpty()) box.unassigned("t") else box.ref("t", id)
        return OutgoingCall(
            "mail.box.DeliverItems",
            Command(
                "c-1",
                "r-1",
                ref,
                mapOf("items" to listOf("mug")),
                expectedVersion,
                Scope("alice"),
                causation = ROOT
            ),
        )
    }

    private fun result(
        call: OutgoingCall,
        status: CommandResult.Status = CommandResult.Status.SUCCEEDED,
        error: ErrorInfo? = null,
        results: Map<String, Any> = emptyMap(),
    ) = CommandResult(
        commandId = call.command.id,
        requestId = call.command.requestId,
        correlationId = "root",
        ref = call.command.ref,
        hop = Hop.committed("mail"),
        function = FunctionInfo(FunctionKind.COMMAND, "mail", "box", "DeliverItems"),
        status = status,
        version = 1,
        error = error,
        signalTime = 1L,
        results = results,
    )

    private fun caller(service: String? = SERVICE, timeout: Duration = 5.seconds) =
        HttpCommandCaller(mapOf("mail" to base), service, timeout = timeout, contracts = MAIL)

    @Test
    fun `a call should be the command's route with its request id, its call and the service's name`(): Unit =
        runBlocking {
            val call = call(expectedVersion = 3)
            answer = Triple(200, "application/json", WowJson.mapper.writeValueAsBytes(result(call)))
            val trace = object : TraceContext() {
                override val fields: Map<String, String> = mapOf("traceparent" to "00-trace-span-01")
            }
            val result = withContext(trace) { caller().call(call) }
            result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val request = taken.single()
            request.path.assert().isEqualTo("/mail/box/a%20b%2Fc/deliver-items")
            request.headers[WowHeaders.SERVICE].assert().isEqualTo(SERVICE)
            request.headers[WowHeaders.REQUEST_ID].assert().isEqualTo("r-1")
            request.headers[WowHeaders.IF_MATCH].assert().isEqualTo("\"3\"")
            request.headers["traceparent"].assert().isEqualTo("00-trace-span-01")
            WowJson.mapper.readTree(request.body)["items"][0].asString().assert().isEqualTo("mug")
            val context = CallWires.decode(request.headers.getValue(WowHeaders.CALL))
            context.commandId.assert().isEqualTo("c-1")
            Scope(context.ownerId, context.spaceId).assert().isEqualTo(Scope("alice"))
            context.causation.assert().isEqualTo(ROOT)
        }

    @Test
    fun `an id a proxy resolves away should reject the call as its target does, and send nothing`(): Unit = runBlocking {
        listOf(".", "..", "a/../b", "..;x").forEach { id ->
            val call = call(id)
            val result = caller().call(call)
            result.status.assert().describedAs(id).isEqualTo(CommandResult.Status.REJECTED)
            result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            result.hop.assert().isEqualTo(Hop.committed("mail"))
            result.function.assert().isEqualTo(FunctionInfo(FunctionKind.COMMAND, "mail", "box", "DeliverItems"))
            listOf(result.commandId, result.requestId).assert().containsExactly("c-1", "r-1")
            result.ref.assert().isEqualTo(call.command.ref)
            // As the target's own refusal: the command's chain, and no version.
            result.correlationId.assert().isEqualTo("c-1")
            result.version.assert().isNull()
        }
        taken.assert().isEmpty()
    }

    /**
     * #7856: a call carries its inherited wait's origin as `(service, node)` alone, never an internal address.
     */
    @Test
    fun `a call should carry its wait origin by service and node without any address`(): Unit =
        runBlocking {
            val origin = Origin("shop-service", "shop-0")
            val wait = WaitContext(
                "w-1",
                origin,
                listOf(Hop.committed("mail")),
                System.currentTimeMillis() + 60_000,
            )
            val call = call().let { OutgoingCall(it.type, it.command, wait) }
            answer = Triple(200, "application/json", WowJson.mapper.writeValueAsBytes(result(call)))
            caller().call(call).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val header = taken.single().headers.getValue(WowHeaders.CALL)
            val decoded = CallWires.decode(header).wait!!
            decoded.origin.service.assert().isEqualTo("shop-service")
            decoded.origin.node.assert().isEqualTo("shop-0")
            val originJson = WowJson.mapper.readTree(me.ahoo.wow.api.wire.CallHeader.decode(header))["wait"]["origin"]
            originJson.has("address").assert().isFalse()
        }

    @Test
    fun `a creation that leaves its id to the target should take the route without an id`(): Unit = runBlocking {
        val call = call(id = "")
        answer = Triple(200, "application/json", WowJson.mapper.writeValueAsBytes(result(call)))
        caller(service = null).call(call)
        val request = taken.single()
        request.path.assert().isEqualTo("/mail/box/deliver-items")
        request.headers.containsKey(WowHeaders.SERVICE).assert().isFalse()
        request.headers.containsKey(WowHeaders.IF_MATCH).assert().isFalse()
    }

    @Test
    fun `a command whose body names its aggregate should take the route without an id, its body naming it`(): Unit =
        runBlocking {
            val contracts = contractOf(box, HttpCommandClientTest.Restock::class.java, idProperty = "boxId")
                .map { it.manifest }
            val caller = HttpCommandCaller(mapOf("mail" to base), SERVICE, contracts = contracts)
            listOf(mapOf("boxId" to "a b", "quantity" to 1), mapOf("quantity" to 2)).forEach { body ->
                val call = OutgoingCall(
                    "mail.box.Restock",
                    Command("c-1", "r-1", box.ref("t", "a b"), body, scope = Scope("alice"), causation = ROOT),
                )
                answer = Triple(200, "application/json", WowJson.mapper.writeValueAsBytes(result(call)))
                caller.call(call)
            }
            taken.map { it.path }.assert().containsOnly("/mail/box/restock")
            taken.map { WowJson.mapper.readTree(it.body)["boxId"].asString() }.assert().containsOnly("a b")
        }

    @Test
    fun `a problem with a result should answer the result`(): Unit = runBlocking {
        val call = call()
        val rejected = result(call, CommandResult.Status.REJECTED, ErrorInfo("mail.box.full", "Full."))
        answer = Triple(422, "application/problem+json", WowJson.mapper.writeValueAsBytes(mapOf("result" to rejected)))
        caller().call(call).error!!.code.assert().isEqualTo("mail.box.full")
    }

    /** [call] as a saga that handles the commit [source] makes it; null for one that names none. */
    private fun sourced(source: String? = "append-1") = call().let {
        OutgoingCall(it.type, it.command.copyWith(sourceAppendId = source))
    }

    private fun conflict(body: String, status: Int = 409) {
        answer = Triple(status, "application/problem+json", body.toByteArray())
    }

    @Test
    fun `a call should name its source commit, and a 409 that says it conflicts name the one stored, if any`() {
        val answers = mapOf(
            """{"storedSourceAppendId":"append-0"}""" to "append-0",
            "{}" to null,
            """{"storedSourceAppendId":null}""" to null,
            // A later release may say more.
            """{"storedSourceAppendId":"append-0","later":1}""" to "append-0",
        )
        answers.forEach { (member, stored) ->
            taken.clear()
            val body =
                """{"type":"about:blank","title":"Conflict","status":409,"retry":"none","sourceConflict":$member}"""
            conflict(body)
            assertThrows<SourceConflictCallException> { runBlocking { caller().call(sourced()) } }
                .stored.assert().describedAs(member).isEqualTo(stored)
            CallWires.decode(taken.single().headers.getValue(WowHeaders.CALL)).sourceAppendId
                .assert().isEqualTo("append-1")
        }
    }

    /** Each differs in one thing from a source conflict: taken for one, it would park a saga that should go on. */
    @Test
    fun `any other 409 should stay the problem it is`(): Unit = runBlocking {
        val member = """"sourceConflict":{"storedSourceAppendId":"append-0"}"""
        val others = mapOf(
            "no member" to """{"status":409}""",
            "a code" to """{"status":409,"code":"wow.command.contended",$member}""",
            "a code its type names" to """{"status":409,"type":"urn:wow:error:mail.box.taken",$member}""",
            "a result of a later format" to """{"status":409,"result":{"format":99},$member}""",
            "a member that is no object" to """{"status":409,"sourceConflict":"append-0"}""",
            "a stored id that is no text" to """{"status":409,"sourceConflict":{"storedSourceAppendId":5}}""",
            "a blank stored id" to """{"status":409,"sourceConflict":{"storedSourceAppendId":" "}}""",
        )
        others.forEach { (case, body) ->
            conflict(body)
            assertThrows<WowProblemException>(case) { caller().call(sourced()) }
                .status.assert().describedAs(case).isEqualTo(409)
        }
        conflict("""{"status":422,$member}""", status = 422)
        assertThrows<WowProblemException> { caller().call(sourced()) }.status.assert().isEqualTo(422)
        // To a call that names no source, no answer is a conflict of it.
        conflict("""{"status":409,$member}""")
        assertThrows<WowProblemException> { caller().call(sourced(source = null)) }.status.assert().isEqualTo(409)

        // A domain's rejection with a member of that name is the rejection its saga handles.
        val conflictExt = mapOf("sourceConflict" to emptyMap<String, Any>())
        val error = ErrorInfo("mail.box.taken", "Taken.", extensions = conflictExt)
        val rejected = result(sourced(), CommandResult.Status.REJECTED, error)
        conflict("""{"status":409,"result":${WowJson.mapper.writeValueAsString(rejected)},$member}""")
        caller().call(sourced()).error!!.code.assert().isEqualTo("mail.box.taken")
    }

    @Test
    fun `decimals in the results and in a rejection's extensions should keep their exact value (D122)`(): Unit =
        runBlocking {
            val call = call()
            val total = BigDecimal("2.50")
            answer = Triple(
                200,
                "application/json",
                WowJson.mapper.writeValueAsBytes(result(call, results = mapOf("total" to total))),
            )
            caller().call(call).results["total"].assert().isEqualTo(total)

            val rejected = result(
                call,
                CommandResult.Status.REJECTED,
                ErrorInfo("mail.box.full", "Full.", extensions = mapOf("limit" to BigDecimal("10.00"))),
            )
            answer = Triple(422, "application/problem+json", WowJson.mapper.writeValueAsBytes(mapOf("result" to rejected)))
            caller().call(call).error!!.extensions["limit"].assert().isEqualTo(BigDecimal("10.00"))
        }

    @Test
    fun `an answer without a result should fail the call`() {
        answer = Triple(503, "text/plain", "down".toByteArray())
        assertThrownBy<WowProblemException> { runBlocking { caller().call(call()) } }
        answer = Triple(401, "application/problem+json", """{"status":401}""".toByteArray())
        assertThrownBy<WowProblemException> { runBlocking { caller().call(call()) } }
        answer = Triple(200, "application/json", "not json".toByteArray())
        assertThrownBy<WowProblemException> { runBlocking { caller().call(call()) } }
    }

    @Test
    fun `an answer that says nothing of the outcome should be retried by the saga's subscription (#10452)`() {
        val bounded = HttpCommandCaller(
            HttpTransport(
                EndpointResolver.of(emptyMap(), mapOf("mail" to base)),
                ClientMode.Service(SERVICE),
                HttpCommandCaller.client(),
                5.seconds,
                RetryPolicy.NONE,
                maxResponseBytes = 32,
            ),
            CommandIndex(MAIL),
        )
        listOf(
            Triple(500, "text/html", "<html>Oops</html>") to "http.500",
            Triple(200, "application/json", """{"pad":"${"x".repeat(64)}"}""") to FrameworkCodes.COMMAND_UNKNOWN,
        ).forEach { (sent, code) ->
            taken.clear()
            answer = Triple(sent.first, sent.second, sent.third.toByteArray())
            val failure = assertThrows<WowProblemException> { runBlocking { bounded.call(call()) } }
            failure.code.assert().isEqualTo(code)
            failure.retry.assert().describedAs(code).isEqualTo(RetryAdvice.SAME_REQUEST)
            FailureClassification.DEFAULT.classify(failure, null).assert().isEqualTo(FailureClass.RECOVERABLE)
            // Not sent again here: the subscription's retries are the ones that count.
            taken.assert().hasSize(1)
        }
    }

    @Test
    fun `a target that is down or unknown should fail the call`() {
        withRefusingPort { closed ->
            val down = HttpCommandCaller(
                mapOf("mail" to URI.create("http://127.0.0.1:$closed")),
                timeout = 500.milliseconds
            )
            assertThrownBy<WowProblemException> { runBlocking { down.call(call()) } }
        }
        val unknown = HttpCommandCaller(emptyMap())
        assertThrownBy<WowProblemException> { runBlocking { unknown.call(call()) } }
    }

    @Test
    fun `a peer found by discovery with no node up for the moment should be an outage the saga retries`() {
        val discovered = object : EndpointResolver {
            override suspend fun resolve(context: String, port: Port): URI? = null

            override suspend fun reaches(context: String, port: Port): Boolean = context == "mail"
        }
        val caller = HttpCommandCaller(discovered, SERVICE, HttpCommandCaller.client(), 5.seconds, contracts = MAIL)
        caller.reaches("mail").assert().isTrue()
        val outage = caught<WowProblemException> { runBlocking { caller.call(call()) } }
        outage.code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        outage.message.assert().contains("The lookup of mail lists no node on its internal port now.")
        // Systemic: the subscription waits for the peer to come back rather than parking the aggregate.
        FailureClassification.DEFAULT.classify(outage, null).assert().isEqualTo(FailureClass.SYSTEMIC)
        taken.assert().isEmpty()
    }

    @Test
    fun `a caller should reach only the contexts its endpoints give an internal URL`() {
        val fixed = HttpCommandCaller(mapOf("mail" to base))
        fixed.reaches("mail").assert().isTrue()
        fixed.reaches("box").assert().isFalse()
        val publicOnly = HttpCommandCaller(
            EndpointResolver.of(mapOf("box" to base)),
            null,
            HttpCommandCaller.client(),
            5.seconds,
        )
        publicOnly.reaches("box").assert().isFalse()
        val discovered = HttpCommandCaller(
            EndpointResolver { context, port -> base.takeIf { context == "mail" && port == Port.INTERNAL } },
            null,
            HttpCommandCaller.client(),
            5.seconds,
        )
        discovered.reaches("mail").assert().isTrue()
        discovered.reaches("box").assert().isFalse()
    }

    @Test
    fun `a caller should take http URLs and a positive timeout, `(): Unit = runBlocking {
        assertThrownBy<IllegalArgumentException> { HttpCommandCaller(mapOf("mail" to URI.create("ftp://host"))) }
        assertThrownBy<IllegalArgumentException> { HttpCommandCaller(mapOf("mail" to base), timeout = Duration.ZERO) }
        HttpCommandCaller(mapOf("mail" to URI.create("https://mail.example"))).assert().isNotNull()
    }

    private companion object {
        const val SERVICE = "basket-service"
        val ROOT = Causation("root", "basket/t/alice@2")

        /** The contract of `mail.box`, whose commands the calls are routed by. */
        val MAIL = contractOf(AggregateType("mail", "box"), HttpCommandClientTest.DeliverItems::class.java)
            .map { it.manifest }
    }
}
