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
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.core.JacksonException
import tools.jackson.core.exc.StreamReadException
import java.math.BigDecimal
import java.net.http.HttpHeaders

/**
 * Numbers a peer or a gateway answers that no `BigDecimal` holds: a body with one is malformed JSON to every reader of
 * the client, on each Jackson minor Wow runs on, where 3.2 throws a raw [NumberFormatException] (#11152).
 */
class PeerNumbersTest {
    data class DeliverItems(val items: List<String>)

    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private val none = HttpHeaders.of(emptyMap()) { _, _ -> true }
    private val ref = BOX.ref("t1", "b-1")
    private val endpoints = EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base))
    private val client = WowClient.openService(
        "reader-service",
        endpoints,
        WowClientOptions(retry = RetryPolicy.NONE),
        contracts = contractOf(BOX, DeliverItems::class.java),
    )
    private val alice = Caller.of(tenantId = "t1")
    private val user = WowClient.openUser(
        UserCredential.NONE,
        endpoints,
        WowClientOptions(retry = RetryPolicy.NONE),
        contracts = contractOf(BOX, DeliverItems::class.java),
    ).commands

    private fun deliver() =
        CommandRequest.builder(ref, DeliverItems(emptyList())).requestId("req-7").build()

    private fun raw(body: String, status: Int = 200) =
        Reply(status, mapOf("Content-Type" to "application/json"), body.toByteArray())

    /** A rejection whose extension `limit` is written as [number]. */
    private fun rejected(number: String): String = WowJson.mapper.writeValueAsString(
        resultOf(
            ref,
            CommandResult.Status.REJECTED,
            ErrorInfo("mail.box.full", "Full.", extensions = mapOf("limit" to 424_242)),
        ),
    ).also { check("424242" in it) }.replace("424242", number)

    @Test
    fun `the client's JSON reads such a number as malformed JSON, whole or typed`() {
        OVERFLOWING.forEach { number ->
            val json = """{"a":[$number]}"""
            val mapper = ClientJson.mapper
            caught<StreamReadException> { mapper.readTree(json.toByteArray()) }
            caught<StreamReadException> { mapper.readTree(json) }
            caught<JacksonException> { mapper.readValue(json.toByteArray(), Map::class.java) }
            caught<JacksonException> { CommandResults.read(rejected(number).toByteArray()) }
            CommandResults.readOrNull(rejected(number).toByteArray()).assert().describedAs(number).isNull()
        }
    }

    @Test
    fun `the widest decimal a store holds should still be read whole`() {
        val widest = "9".repeat(131_072) + "." + "1".repeat(16_383)
        ClientJson.mapper.readTree("""{"a":$widest}""")["a"].decimalValue().assert().isEqualTo(BigDecimal(widest))
        CommandResults.read(rejected(widest).toByteArray()).error!!.extensions["limit"]
            .assert().isEqualTo(BigDecimal(widest))
    }

    @Test
    fun `a problem's body with such a number should be no problem, its text the detail`() {
        OVERFLOWING.forEach { number ->
            val body = """{"status":409,"code":"wow.command.busy","limit":$number}"""
            Problems.read(409, none, body.toByteArray()).apply {
                code.assert().describedAs(number).isNull()
                retry.assert().isEqualTo(RetryAdvice.NONE)
                detail.assert().isEqualTo(body)
                extensions.assert().isEmpty()
            }
            Problems.read(502, none, body.toByteArray()).retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
            Problems.ofMembers(body).status.assert().describedAs(number).isEqualTo(500)
            Problems.ofMembers("""{"status":$number}""").status.assert().describedAs(number).isEqualTo(500)
        }
    }

    @Test
    fun `a member written out past the client's digits should be left out, its problem kept`() {
        listOf("1e200000", "1e2147483647", "-1e200000", """{"deep":[1e200000]}""").forEach { value ->
            val body = """{"status":409,"code":"wow.command.busy","limit":$value,"max":5}"""
            listOf(Problems.read(409, none, body.toByteArray()), Problems.ofMembers(body)).forEach {
                it.status.assert().describedAs(value).isEqualTo(409)
                it.code.assert().isEqualTo("wow.command.busy")
                it.extensions.assert().isEqualTo(mapOf("max" to 5))
            }
        }
    }

    @Test
    fun `a command answered so should end as its catalog problem, naming its request id`() {
        peer.reply(raw("""{"limit":1e2147483648}""", 502))
        caught<WowProblemException> { runBlocking { client.commands.of(alice).wait(deliver()) } }.apply {
            status.assert().isEqualTo(502)
            retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
            requestId.assert().isEqualTo("req-7")
        }
        peer.reply(raw(rejected("1e2147483648")))
        caught<WowProblemException> { runBlocking { client.commands.of(alice).wait(deliver()) } }.apply {
            code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            requestId.assert().isEqualTo("req-7")
            message.assert().contains("holds no result").doesNotContain("2147483648")
        }
    }

    @Test
    fun `a command's stream should end as unknown on such a result and such an end`() {
        listOf(
            "event: committed\ndata: ${rejected("1e2147483648")}\n\n",
            "event: end\ndata: {\"reason\":\"complete\",\"at\":1e2147483648}\n\n",
        ).forEach { event ->
            peer.reply(Reply.events(event))
            caught<WowProblemException> { runBlocking { user.stream(deliver()).toList() } }.apply {
                code.assert().describedAs(event).isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
                requestId.assert().isEqualTo("req-7")
            }
        }
    }

    @Test
    fun `a query answered so should fail as on malformed JSON`() {
        val boxes = client.queries.of(alice).snapshots(BOX)
        val body = """{"list":[{"limit":1e2147483648}],"limited":false}"""
        fun assertMalformedQuery(call: suspend () -> Any?) {
            caught<WowProblemException> { runBlocking { call() } }.apply {
                status.assert().isEqualTo(502)
                code.assert().isEqualTo(FrameworkCodes.QUERY_FAILED)
                retry.assert().isEqualTo(RetryAdvice.NONE)
                cause.assert().isInstanceOf(StreamReadException::class.java)
            }
        }
        peer.reply(raw(body))
        assertMalformedQuery { boxes.single(SingleQuery(MatchAllFilter)) }
        assertMalformedQuery { boxes.state("b-1") }
        assertMalformedQuery { boxes.list(ListQuery(MatchAllFilter)).toList() }
        listOf("row", "end").forEach { name ->
            peer.reply(Reply.events("event: $name\ndata: {\"n\":1e2147483648}\n\n"))
            assertMalformedQuery { boxes.stream(ListQuery(MatchAllFilter)).toList() }
        }
        peer.reply(Reply.events("event: error\ndata: {\"status\":409,\"n\":1e2147483648}\n\n"))
        caught<WowProblemException> { runBlocking { boxes.stream(ListQuery(MatchAllFilter)).toList() } }
            .status.assert().isEqualTo(500)
    }

    @Test
    fun `a dataset listing answered so should fail as wow-query-failed`() {
        peer.reply(raw("""{"datasets":[],"n":1e2147483648}"""))
        caught<WowProblemException> { runBlocking { client.datasetsOf("mail", alice).list() } }.apply {
            code.assert().isEqualTo(FrameworkCodes.QUERY_FAILED)
            message.assert().contains("malformed JSON")
        }
    }

    @Test
    fun `an access question answered so, or with a time to live past an Int, should fail closed`() {
        AccessResolveClient("reader-service", endpoints, { mapOf("CoSec-Identity" to "token") }).use { access ->
            val asker = Caller.of(tenantId = "t1", subject = "alice")
            fun ask() = caught<AccessResolveException> {
                runBlocking { access.resolve(asker, listOf(AccessResolveRequest.of(BOX, "list"))) }
            }
            val result = """"aggregate":"mail.box","authorized":true,"predicate":{"type":"allowed"}""""
            listOf(
                """{"results":[{$result,"ttlSeconds":20}],"n":1e2147483648}""",
                """{"results":[{$result,"ttlSeconds":1e2147483648}]}""",
                """{"results":[{$result,"ttlSeconds":99999999999}]}""",
            ).forEach { body ->
                peer.reply(raw(body))
                ask().apply {
                    code.assert().describedAs(body).isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
                    peerDecided.assert().isFalse()
                }
            }
            peer.reply(raw("""{"n":1e2147483648}""", 403))
            ask().status.assert().isEqualTo(403)
        }
    }

    private companion object {
        /** Exponents no `Int` holds: neither a scale nor a `BigDecimal`. */
        val OVERFLOWING = listOf("1e2147483648", "-1e2147483648", "1e-2147483648", "1e999999999999")
    }
}
