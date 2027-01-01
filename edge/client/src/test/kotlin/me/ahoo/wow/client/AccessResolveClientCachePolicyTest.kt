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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.FrameworkErrors
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** Refusal cache-policy tests for [AccessResolveClient]: only decided denials cache; undecided ones evict. */
class AccessResolveClientCachePolicyTest {
    private val document = AggregateType("docs", "document")

    private val alice = Caller.of(
        tenantId = "t-1",
        scope = Scope("alice", "s-1"),
        subject = "alice",
        attributes = mapOf("departments" to listOf("sales")),
        roles = listOf("analyst"),
    )

    private fun startServer(
        executor: Executor? = null,
        handler: (String, Map<String, List<String>>) -> Pair<Int, String>,
    ): Pair<HttpServer, String> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        if (executor != null) server.executor = executor
        server.createContext(AccessResolveClient.ACCESS_RESOLVE_PATH) { exchange ->
            val reqBody = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val headers = exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.toList() }
            val (status, respBody) = handler(reqBody, headers)
            val bytes = respBody.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        return server to "http://127.0.0.1:${server.address.port}"
    }

    /** An answer that refuses `docs.document` with [denyCode], none when null, to hold for 20 seconds. */
    private fun refusedBy(denyCode: String?): String {
        val member = denyCode?.let { "\"denyCode\":\"$it\"," }.orEmpty()
        return "{\"results\":[{\"aggregate\":\"docs.document\",\"authorized\":false,$member\"ttlSeconds\":20}]}"
    }

    /** An answer that authorizes `docs.document`, to hold for 20 seconds. */
    private val allowed = """{"results":[{"aggregate":"docs.document","authorized":true,""" +
        """"predicate":{"type":"allowed"},"ttlSeconds":20}]}"""

    @Test
    fun `a refusal with a positive TTL is cached only when it decides something of the caller`() = runTest {
        val answer = AtomicReference("")
        val calls = AtomicInteger(0)
        val (server, baseUrl) = startServer { _, _ ->
            calls.incrementAndGet()
            200 to answer.get()
        }
        // Every code of the catalog, then a newer peer's, an application's, none at all, and blank ones.
        val listed = FrameworkErrors.ALL.map { it.code to (it.status < 500 && it.status != 429) }
        listed.map { it.second }.distinct().assert().hasSize(2)
        val cases: List<Pair<String?, Boolean>> =
            listed + listOf("wow.future.unknown" to false, "docs.closed" to true) +
                listOf(null, "", "   ").map { it to false }
        try {
            AccessResolveClient(
                service = "insights-service",
                endpoints = EndpointResolver.of(emptyMap(), mapOf("docs" to URI.create(baseUrl))),
                identityHeaders = { mapOf("CoSec-Identity" to "token-${it.subject}") },
                timeSource = TestTimeSource(),
            ).use { client ->
                val req = AccessResolveRequest.of(document, "list")
                cases.forEach { (code, decided) ->
                    isDecidedRefusal(code).assert().describedAs("$code").isEqualTo(decided)
                    answer.set(refusedBy(code))
                    // A caller of its own for each code, so no answer before it is found in the cache.
                    val caller = Caller.of(tenantId = "t-1", subject = "reader of [$code]")
                    val callsBefore = calls.get()
                    val cachedBefore = client.cacheSize()
                    repeat(2) {
                        val refused = client.resolve(caller, listOf(req)).getValue(document)
                        refused.authorized.assert().describedAs("$code").isFalse()
                        refused.denyCode.assert().isEqualTo(code)
                    }
                    (calls.get() - callsBefore).assert().describedAs("$code").isEqualTo(if (decided) 1 else 2)
                    (client.cacheSize() - cachedBefore).assert().describedAs("$code")
                        .isEqualTo(if (decided) 1 else 0)
                }
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a refusal that decides nothing evicts what an answer before it left in the cache`() {
        val firstTaken = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val (server, baseUrl) = startServer(Executors.newCachedThreadPool()) { _, _ ->
            if (calls.incrementAndGet() == 1) {
                // Asked first and answered last: the answer to the second question is cached by then.
                firstTaken.countDown()
                release.await(10, TimeUnit.SECONDS)
                200 to refusedBy(FrameworkCodes.STORAGE_UNAVAILABLE)
            } else {
                200 to allowed
            }
        }
        try {
            AccessResolveClient(
                service = "insights-service",
                endpoints = EndpointResolver.of(emptyMap(), mapOf("docs" to URI.create(baseUrl))),
                identityHeaders = { mapOf("CoSec-Identity" to "token") },
                requestTimeout = 10.seconds,
            ).use { client ->
                val question = listOf(AccessResolveRequest.of(document, "list"))
                runBlocking(Dispatchers.IO) {
                    val refused = async { client.resolve(alice, question).getValue(document) }
                    firstTaken.await(10, TimeUnit.SECONDS).assert().isTrue()
                    client.resolve(alice, question).getValue(document).authorized.assert().isTrue()
                    client.cacheSize().assert().isEqualTo(1)

                    release.countDown()
                    refused.await().authorized.assert().isFalse()
                    client.cacheSize().assert().isZero()
                    // The next question is asked, not answered from what the peer no longer vouches for.
                    client.resolve(alice, question).getValue(document).authorized.assert().isTrue()
                    calls.get().assert().isEqualTo(3)
                }
            }
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    @Test
    fun `a refusal that decides nothing evicts as it comes in, though another owner then fails the batch`() {
        val image = AggregateType("media", "image")
        val docsTaken = CountDownLatch(1)
        val refuseDocs = CountDownLatch(1)
        val failMedia = CountDownLatch(1)
        val docsCalls = AtomicInteger(0)
        val (docsServer, docsUrl) = startServer(Executors.newCachedThreadPool()) { _, _ ->
            if (docsCalls.incrementAndGet() == 1) {
                // The batch's question, answered once the one after it has left an authorization in the cache.
                docsTaken.countDown()
                refuseDocs.await(10, TimeUnit.SECONDS)
                200 to refusedBy(FrameworkCodes.STORAGE_UNAVAILABLE)
            } else {
                200 to allowed
            }
        }
        val (mediaServer, mediaUrl) = startServer(Executors.newCachedThreadPool()) { _, _ ->
            failMedia.await(10, TimeUnit.SECONDS)
            503 to "{}"
        }
        try {
            AccessResolveClient(
                service = "insights-service",
                endpoints = EndpointResolver.of(
                    emptyMap(),
                    mapOf("docs" to URI.create(docsUrl), "media" to URI.create(mediaUrl)),
                ),
                identityHeaders = { mapOf("CoSec-Identity" to "token") },
                requestTimeout = 20.seconds,
            ).use { client ->
                val ofDocs = AccessResolveRequest.of(document, "list")
                runBlocking(Dispatchers.IO) {
                    val batch = async {
                        caught<AccessResolveException> {
                            client.resolve(alice, listOf(ofDocs, AccessResolveRequest.of(image, "list")))
                        }
                    }
                    docsTaken.await(10, TimeUnit.SECONDS).assert().isTrue()
                    client.resolve(alice, listOf(ofDocs)).getValue(document).authorized.assert().isTrue()
                    client.cacheSize().assert().isEqualTo(1)

                    refuseDocs.countDown()
                    withTimeoutOrNull(5.seconds) { while (client.cacheSize() > 0) delay(5.milliseconds) }
                    // Gone while the other owner still has its question, whose failure then ends the batch.
                    client.cacheSize().assert().isZero()
                    batch.isCompleted.assert().isFalse()
                    failMedia.countDown()
                    batch.await().code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
                    client.cacheSize().assert().isZero()
                }
            }
        } finally {
            refuseDocs.countDown()
            failMedia.countDown()
            docsServer.stop(0)
            mediaServer.stop(0)
        }
    }
}
