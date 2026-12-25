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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.spi.call.OutgoingCall
import org.junit.jupiter.api.Test
import tools.jackson.core.exc.StreamReadException
import java.io.IOException
import java.net.Authenticator
import java.net.ConnectException
import java.net.CookieHandler
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import kotlin.time.Duration.Companion.seconds

/**
 * A problem's message is a caller's answer, which a parked reason keeps as it is ([FailureReasons]): the failure a
 * call or a request ran into is named there by its class, never by its message, which may carry the values it failed
 * on (#6796); the failure itself goes with the problem as its cause, to the node's log.
 */
class FailureMessageValuesTest {
    private val box = AggregateType("mail", "box")

    private val call = OutgoingCall(
        "mail.box.DeliverItems",
        Command(
            "c-1",
            "r-1",
            box.ref("t", "b-1"),
            mapOf("items" to listOf("mug")),
            scope = Scope("alice"),
            causation = Causation("root", "basket/t/alice@2"),
        ),
    )

    /** A client whose every request fails with [failure], as the JDK's does when the exchange breaks. */
    private fun failingWith(failure: Throwable): HttpClient = object : HttpClient() {
        private val real = newHttpClient()

        override fun cookieHandler(): Optional<CookieHandler> = real.cookieHandler()

        override fun connectTimeout(): Optional<java.time.Duration> = real.connectTimeout()

        override fun followRedirects(): Redirect = real.followRedirects()

        override fun proxy(): Optional<ProxySelector> = real.proxy()

        override fun sslContext(): SSLContext = real.sslContext()

        override fun sslParameters(): SSLParameters = real.sslParameters()

        override fun authenticator(): Optional<Authenticator> = real.authenticator()

        override fun version(): Version = real.version()

        override fun executor(): Optional<Executor> = real.executor()

        override fun <T> send(request: HttpRequest, handler: HttpResponse.BodyHandler<T>): HttpResponse<T> =
            throw failure

        override fun <T> sendAsync(
            request: HttpRequest,
            handler: HttpResponse.BodyHandler<T>,
        ): CompletableFuture<HttpResponse<T>> = CompletableFuture.failedFuture(failure)

        override fun <T> sendAsync(
            request: HttpRequest,
            handler: HttpResponse.BodyHandler<T>,
            pushPromiseHandler: HttpResponse.PushPromiseHandler<T>?,
        ): CompletableFuture<HttpResponse<T>> = CompletableFuture.failedFuture(failure)
    }

    private fun callFailing(failure: Throwable): WowProblemException {
        val caller = HttpCommandCaller(
            mapOf("mail" to URI.create("http://127.0.0.1:9")),
            "basket-service",
            failingWith(failure),
            5.seconds,
            contracts = contractOf(box, HttpCommandClientTest.DeliverItems::class.java).map { it.manifest },
        )
        return checkNotNull(runCatching { runBlocking { caller.call(call) } }.exceptionOrNull() as? WowProblemException)
    }

    private fun WowProblemException.assertNamesNoValue(failure: Throwable) {
        message.assert().doesNotContain(SECRET).contains(failure.javaClass.name)
        FailureReasons.DEFAULT.reasonOf(this).assert().doesNotContain(SECRET)
        cause.assert().isSameAs(failure)
    }

    @Test
    fun `a call that fails names its failure's class, never its message`() {
        val failure = IllegalStateException("$SECRET in the request")
        callFailing(failure).assertNamesNoValue(failure)
    }

    @Test
    fun `a call no node takes names its failure's class, never its message`() {
        val failure = ConnectException("$SECRET refused")
        callFailing(failure).assertNamesNoValue(failure)
    }

    @Test
    fun `a call not answered names its failure's class, never its message`() {
        val failure = IOException("$SECRET reset")
        callFailing(failure).assertNamesNoValue(failure)
    }

    @Test
    fun `a request not answered names its failure's class, never its message, whatever its kind`() {
        val request = PeerRequest("mail", "/mail/box", Caller.of(tenantId = "t"), null)
        val failure = IOException("$SECRET reset")
        Exchange.entries.forEach { kind ->
            kind.unanswered(request, failure).detail.assert().describedAs("$kind").doesNotContain(SECRET)
        }
    }

    @Test
    fun `a 2xx answer that does not decode names Jackson's class, never body values (#8115)`() {
        val peer = FakePeer()
        try {
            peer.reply(
                Reply(200, mapOf("Content-Type" to "application/json"), """{"version":"$SECRET"}""".toByteArray()),
            )
            val client = WowClient.openService(
                "basket-service",
                EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
                contracts = contractOf(box, HttpCommandClientTest.DeliverItems::class.java),
            ).commands
            val problem = runCatching {
                runBlocking {
                    client.wait(CommandRequest.to(box.ref("t", "b-1"), HttpCommandClientTest.DeliverItems(emptyList())))
                }
            }.exceptionOrNull() as WowProblemException
            problem.message.assert().contains("MismatchedInputException").doesNotContain(SECRET)
            FailureReasons.DEFAULT.reasonOf(problem).assert().doesNotContain(SECRET)
        } finally {
            peer.close()
        }
    }

    @Test
    fun `a 200 Manifest that does not read names its failure class, never body values (#11022)`() {
        val peer = FakePeer()
        try {
            peer.reply(
                Reply(200, mapOf("Content-Type" to "application/json"), """{"format":"$SECRET"}""".toByteArray()),
            )
            val client = WowClient.openService(
                "basket-service",
                EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
                WowClientOptions(manifestPeers = setOf("mail")),
            )
            val problem = runCatching {
                runBlocking { client.manifestOf("mail", Caller.of(tenantId = "t")) }
            }.exceptionOrNull() as WowProblemException
            problem.message.assert().contains("The Manifest of mail").contains("IllegalArgumentException")
                .doesNotContain(SECRET)
            FailureReasons.DEFAULT.reasonOf(problem).assert().doesNotContain(SECRET)
        } finally {
            peer.close()
        }
    }

    @Test
    fun `a 200 query answer that is no JSON names Jackson's class, never body tokens (#11174)`() {
        val peer = FakePeer()
        try {
            // A bare identifier token is quoted verbatim by Jackson's StreamReadException message.
            val token = "hunter2token"
            peer.reply(Reply(200, mapOf("Content-Type" to "application/json"), token.toByteArray()))
            val client = WowClient.openService(
                "basket-service",
                EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
            )
            val problem = runCatching {
                runBlocking {
                    client.queries.of(Caller.of(tenantId = "t")).snapshots(box).list(ListQuery(MatchAllFilter)).toList()
                }
            }.exceptionOrNull() as WowProblemException
            problem.message.assert()
                .contains("The query of /mail/box/snapshot/query")
                .contains("StreamReadException")
                .doesNotContain(token)
            FailureReasons.DEFAULT.reasonOf(problem).assert().doesNotContain(token)
        } finally {
            peer.close()
        }
    }

    @Test
    fun `a 200 access answer that does not read names its failure's class, never body values (#11192)`() {
        val token = "hunter2token"
        fun result(members: String) = """{"results":[{$members}]}"""
        fun predicate(members: String) =
            result(""""aggregate":"mail.box","authorized":true,"predicate":{$members}""")
        val negativeTtl = result(
            """"aggregate":"mail.box","authorized":true,"predicate":{"type":"allowed"},""" +
                """"policyVersion":"v1","ttlSeconds":-424242""",
        )
        val rows = listOf(
            Triple(token, token, StreamReadException::class.java),
            Triple(result(""""aggregate":"$token""""), token, IllegalArgumentException::class.java),
            Triple(predicate(""""type":"$token""""), token, IllegalArgumentException::class.java),
            Triple(
                predicate(""""type":"comparison","attribute":"dept","valueType":"string","operator":"$token""""),
                token,
                IllegalArgumentException::class.java,
            ),
            Triple(
                predicate(""""type":"comparison","attribute":"dept","valueType":"$token","operator":"is-null""""),
                token,
                IllegalArgumentException::class.java,
            ),
            Triple(
                predicate(""""type":"comparison","attribute":"owner","valueType":"$token","operator":"is-null""""),
                token,
                IllegalArgumentException::class.java,
            ),
            Triple(
                predicate(""""type":"comparison","attribute":"$token","valueType":"string","operator":"equal""""),
                token,
                IllegalArgumentException::class.java,
            ),
            Triple(negativeTtl, "-424242", IllegalArgumentException::class.java),
        )
        FakePeer().use { peer ->
            val endpoints = EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base))
            AccessResolveClient("basket-service", endpoints, { mapOf("CoSec-Identity" to "token") }).use { client ->
                rows.forEach { (body, value, causeType) ->
                    peer.reply(Reply(200, mapOf("Content-Type" to "application/json"), body.toByteArray()))
                    val failure = runCatching {
                        runBlocking {
                            client.resolve(Caller.of(tenantId = "t"), listOf(AccessResolveRequest.of(box, "list")))
                        }
                    }.exceptionOrNull() as AccessResolveException
                    failure.status.assert().describedAs(body).isEqualTo(200)
                    failure.code.assert().describedAs(body).isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
                    failure.peerDecided.assert().describedAs(body).isFalse()
                    val cause = checkNotNull(failure.cause)
                    cause.assert().describedAs(body).isInstanceOf(causeType)
                    cause.message.assert().describedAs(body).contains(value)
                    failure.message.assert().describedAs(body)
                        .contains("context 'mail'")
                        .contains(cause.javaClass.name)
                        .doesNotContain(value)
                    FailureReasons.DEFAULT.reasonOf(failure).assert().describedAs(body).doesNotContain(value)
                }
                peer.taken.size.assert().isEqualTo(rows.size)
                client.cacheSize().assert().isEqualTo(0)
            }
        }
    }

    private companion object {
        const val SECRET = "password=hunter2"
    }
}
