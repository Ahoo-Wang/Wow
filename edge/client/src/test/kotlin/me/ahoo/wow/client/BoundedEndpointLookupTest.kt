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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The lookup of a peer's nodes ends within its request's bound, in [HttpTransport] and in [AccessResolveClient]: one
 * that hangs is an outage of the peer, and after an attempt that may have committed it leaves that outcome unknown.
 */
class BoundedEndpointLookupTest {
    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private val ref = BOX.ref("t1", "box-1")

    private fun deliver() = CommandRequest.to(ref, HttpCommandClientTest.DeliverItems(emptyList()))

    /** A resolver whose lookups answer the peer's node [answered] times, then hang until they are cancelled. */
    private inner class Hanging(private val answered: Int = 0) : EndpointResolver {
        val lookups = AtomicInteger()
        val cancelled = AtomicInteger()

        override suspend fun resolve(context: String, port: Port): URI? = resolveAll(context, port).firstOrNull()

        override suspend fun resolveAll(context: String, port: Port): List<URI> {
            if (lookups.getAndIncrement() < answered) return listOf(peer.base)
            try {
                awaitCancellation()
            } finally {
                cancelled.incrementAndGet()
            }
        }

        override suspend fun reaches(context: String, port: Port): Boolean = true
    }

    private fun client(endpoints: EndpointResolver) = WowClient.open(
        ClientMode.Service("reader-service"),
        endpoints,
        WowClientOptions(timeout = BOUND, retry = RetryPolicy.of(maxAttempts = 3, backoff = 1.milliseconds)),
        contracts = contractOf(BOX, HttpCommandClientTest.DeliverItems::class.java),
    )

    @Test
    fun `a first lookup that hangs fails as peer unavailable at its bound, not retried`(): Unit = runBlocking {
        val calls: List<suspend (WowClient) -> Any?> = listOf(
            { it.commands.wait(deliver()) },
            { it.queries.of(Caller.of(tenantId = "t1")).snapshots(BOX).list(ListQuery(MatchAllFilter)).toList() },
        )
        calls.forEach { call ->
            val endpoints = Hanging()
            val failure = withTimeout(LIMIT) { caught<WowProblemException> { call(client(endpoints)) } }
            failure.code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
            failure.retry.assert().isEqualTo(RetryAdvice.NEW_REQUEST)
            failure.cause.assert().isInstanceOf(LookupTimedOut::class.java)
            failure.message.assert().contains("The lookup of mail's internal port did not end within $BOUND.")
            // Each retry would wait as long again: one lookup, cancelled, and nothing sent.
            endpoints.lookups.get().assert().isEqualTo(1)
            endpoints.cancelled.get().assert().isEqualTo(1)
            peer.taken.assert().isEmpty()
        }
    }

    @Test
    fun `a lookup that hangs after an open attempt keeps the unknown outcome and its request id`(): Unit = runBlocking {
        val endpoints = Hanging(answered = 1)
        peer.reply(Reply.problem(503, mapOf("code" to FrameworkCodes.COMMAND_UNKNOWN), "0"))
        val failure = withTimeout(LIMIT) {
            caught<WowProblemException> { client(endpoints).commands.wait(deliver()) }
        }
        failure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        failure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
        failure.requestId.assert().isEqualTo(peer.taken.single().headers["Wow-Request-Id"])
        failure.suppressed.single().assert().isInstanceOf(LookupTimedOut::class.java)
        endpoints.lookups.get().assert().isEqualTo(2)
        endpoints.cancelled.get().assert().isEqualTo(1)
    }

    @Test
    fun `a caller that leaves while the lookup hangs is cancelled, with an attempt open`(): Unit = runBlocking {
        val looking = CompletableDeferred<Unit>()
        val lookups = AtomicInteger()
        val endpoints = object : EndpointResolver {
            override suspend fun resolve(context: String, port: Port): URI? = null

            override suspend fun resolveAll(context: String, port: Port): List<URI> {
                if (lookups.getAndIncrement() == 0) return listOf(peer.base)
                looking.complete(Unit)
                awaitCancellation()
            }

            override suspend fun reaches(context: String, port: Port): Boolean = true
        }
        peer.reply(Reply.problem(503, mapOf("code" to FrameworkCodes.COMMAND_UNKNOWN), "0"))
        val commands = WowClient.open(
            ClientMode.Service("reader-service"),
            endpoints,
            contracts = contractOf(BOX, HttpCommandClientTest.DeliverItems::class.java),
        ).commands
        var problem: Throwable? = null
        val job = launch {
            try {
                commands.wait(deliver())
            } catch (ended: WowProblemException) {
                problem = ended
            }
        }
        looking.await()
        job.cancelAndJoin()
        job.isCancelled.assert().isTrue()
        problem.assert().isNull()
    }

    private fun failing(failure: Throwable): EndpointResolver = object : EndpointResolver {
        override suspend fun resolve(context: String, port: Port): URI? = null
        override suspend fun resolveAll(context: String, port: Port): List<URI> = throw failure
    }

    @Test
    fun `what the resolver fails with leaves the lookup as the same instance, its own cancellation too`(): Unit =
        runBlocking {
            listOf(
                IllegalStateException("lookup"),
                NotImplementedError("lookup"),
                OutOfMemoryError("heap"),
                CancellationException("the registry's own"),
            ).forEach { failure ->
                caught<Throwable> { failing(failure).nodesWithin(LIMIT, "mail", Port.INTERNAL) }
                    .assert().isSameAs(failure)
            }
        }

    /** A resolver whose lookup hangs, and fails with [failure] as it cleans up once it is cancelled. */
    private fun failingCleanup(failure: Throwable): EndpointResolver = object : EndpointResolver {
        override suspend fun resolve(context: String, port: Port): URI? = null

        override suspend fun resolveAll(context: String, port: Port): List<URI> = try {
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw failure.apply { addSuppressed(cancelled) }
        }
    }

    @Test
    fun `a fatal JVM error a hanging lookup meets as it cleans up is thrown itself, not its timeout`() = runTest {
        val fatal = OutOfMemoryError("heap")
        listOf(fatal, IllegalStateException("cleanup", fatal)).forEach { failure ->
            caught<Throwable> { failingCleanup(failure).nodesWithin(BOUND, "mail", Port.INTERNAL) }
                .assert().describedAs("$failure").isSameAs(fatal)
        }
        // So it is through the client, which would answer a timeout as wow.peer.unavailable.
        caught<Throwable> { client(failingCleanup(fatal)).commands.wait(deliver()) }.assert().isSameAs(fatal)
        // Any other failure of the cleanup is the lookup's own affair: its bound had passed.
        caught<Throwable> {
            failingCleanup(IllegalStateException("cleanup")).nodesWithin(BOUND, "mail", Port.INTERNAL)
        }.assert().isInstanceOf(LookupTimedOut::class.java)
    }

    @Test
    fun `a fatal JVM error is thrown itself also when the caller left the lookup`(): Unit = runBlocking {
        val fatal = OutOfMemoryError("heap")
        var met: Throwable? = null
        val looking = launch(start = CoroutineStart.UNDISPATCHED) {
            met = caught<Throwable> { failingCleanup(fatal).nodesWithin(LIMIT, "mail", Port.INTERNAL) }
        }
        looking.cancelAndJoin()
        met.assert().isSameAs(fatal)
    }

    @Test
    fun `a timeout without an end is refused, and an infinite bound of a lookup is the default one`() = runTest {
        val infinite = Duration.INFINITE
        listOf<() -> Any>(
            { WowClientOptions(timeout = infinite) },
            { WowClientOptions(connectTimeout = infinite) },
            { WowClientOptions(timeouts = mapOf("bank" to BOUND, "mail" to infinite)) },
            {
                AccessResolveClient(
                    service = "insights-service",
                    endpoints = EndpointResolver.NONE,
                    identityHeaders = { emptyMap() },
                    requestTimeout = infinite,
                )
            },
        ).forEach { refused ->
            caught<IllegalArgumentException> { refused() }.message.assert().contains("positive and finite")
        }
        val endpoints = Hanging()
        // On the test's clock, so the default bound passes at once.
        caught<LookupTimedOut> { endpoints.nodesWithin(infinite, "mail", Port.INTERNAL) }
            .message.assert().contains("did not end within ${WowClient.DEFAULT_TIMEOUT}")
        endpoints.cancelled.get().assert().isEqualTo(1)
    }

    @Test
    fun `a lookup that notices its bound without suspending is timed out, not cancelled`(): Unit = runBlocking {
        // It holds its thread past the bound, then meets the timeout's cancellation at a point that does not suspend.
        val late = object : EndpointResolver {
            override suspend fun resolve(context: String, port: Port): URI? = null

            override suspend fun resolveAll(context: String, port: Port): List<URI> {
                Thread.sleep(BOUND.inWholeMilliseconds)
                yield()
                return listOf(peer.base)
            }
        }
        withContext(Dispatchers.Default) {
            caught<LookupTimedOut> { late.nodesWithin(1.milliseconds, "mail", Port.PUBLIC) }
        }.message.assert().isEqualTo("The lookup of mail's public port did not end within 1ms.")
    }

    @Test
    fun `an access question whose lookup hangs, by context or by service, fails closed`() = runTest {
        val document = AggregateType("docs", "document")
        val byService = object : EndpointResolver {
            override suspend fun resolve(context: String, port: Port): URI? = null
            override suspend fun resolveAllService(service: String, port: Port): List<URI> = awaitCancellation()
        }
        listOf(Hanging() to null, byService to "docs-service").forEach { (endpoints, service) ->
            AccessResolveClient(
                service = "insights-service",
                endpoints = endpoints,
                identityHeaders = { mapOf("CoSec-Identity" to "token") },
                requestTimeout = BOUND,
            ).use { client ->
                val failure = caught<AccessResolveException> {
                    client.resolve(
                        Caller.of(tenantId = "t-1", subject = "alice"),
                        listOf(AccessResolveRequest.of(document, "list", service)),
                    )
                }
                failure.code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
                failure.status.assert().isNull()
                failure.peerDecided.assert().isFalse()
                failure.message.assert().contains("context 'docs' did not end within $BOUND")
                client.cacheSize().assert().isZero()
            }
        }
    }

    private companion object {
        /** The bound of each request, and so of its lookups. */
        val BOUND = 300.milliseconds

        /** What no lookup here takes, hung or not. */
        val LIMIT = 10.seconds
    }
}
