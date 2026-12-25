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

package me.ahoo.wow.http

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CountResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.query.QueryHandler
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryStorageUnavailableException
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.test.web.reactive.server.WebTestClient
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A store that is unavailable (C.1 finding F2) is answered on every route as the retryable `wow.storage.unavailable`:
 * a 503 problem with `Retry-After`, a command's with its FAILED result, never the server's bare 500.
 */
class StorageUnavailableRoutesTest {
    private fun Answer.assertUnavailable() {
        status.assert().isEqualTo(503)
        contentType.assert().isEqualTo("application/problem+json")
        val retryAfter = headers.getFirst(HttpHeaders.RETRY_AFTER)
        retryAfter.assert().isEqualTo(FrameworkErrors.RETRY_AFTER_SECONDS.toString())
        body!!["code"].asString().assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
        body!!["type"].asString().assert().isEqualTo("urn:wow:error:${FrameworkCodes.STORAGE_UNAVAILABLE}")
    }

    @Test
    fun `a command whose request id cannot be looked up should be the retryable problem, its retry committing once`() {
        val node = HttpNode()
        val request = mapOf(WowHeaders.REQUEST_ID to "add-1")
        node.unavailable = true
        val failed = node.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""", headers = request)
        failed.assertUnavailable()
        failed.body!!["detail"].asString().assert().isEqualTo("The log is unavailable; retry later.")
        val result = failed.body!!["result"]
        result["status"].asString().assert().isEqualTo("failed")
        result["requestId"].asString().assert().isEqualTo("add-1")
        result["hop"]["stage"].asString().assert().isEqualTo("committed")
        result["error"]["code"].asString().assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
        node.commands.assert().isEmpty()

        node.unavailable = false
        val retried = node.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""", headers = request)
        retried.status.assert().isEqualTo(200)
        retried.body!!["version"].asInt().assert().isEqualTo(1)
        node.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""", headers = request)
            .body!!["duplicate"].asBoolean().assert().isTrue()
        node.commands.assert().hasSize(1)
    }

    @Test
    fun `a state read on a store that is down should be the retryable problem`() {
        val node = HttpNode()
        node.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""").status.assert().isEqualTo(200)
        node.unavailable = true
        node.get("/shop/cart/c-1/state?version=1").assertUnavailable()
        node.get("/shop/cart/c-1/state/trace").assertUnavailable()
    }

    /**
     * #7063: a peer's read on the internal port whose store is down is the same problem, titled as the code is
     * everywhere ("Storage unavailable"), never the status's reason phrase.
     */
    @Test
    fun `a peer's state read on a store that is down should be the retryable problem, titled as its code`() {
        val node = HttpNode()
        node.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""").status.assert().isEqualTo(200)
        val peer = WebTestClient.bindToRouterFunction(
            peerReadRoutes(
                node.manifest,
                node.gateway,
                DeclaredServices.resolver(TENANT),
                node.httpQueries,
                node.reads,
            ),
        ).build()
        val root = CallHeaders.format(CallContext.of("c", TENANT, Scope("alice"), Causation("c", "c")))
        node.unavailable = true
        val answer = peer.get().uri("/shop/cart/c-1/state")
            .headers {
                it.set(WowHeaders.SERVICE, "basket-service")
                it.set(WowHeaders.CALL, root)
            }
            .answer()
        answer.assertUnavailable()
        answer.body!!["title"].asString().assert().isEqualTo("Storage unavailable")
    }

    @Test
    fun `an events query on a log that is down should be the retryable problem, not a query failure`() {
        val node = QueryNode()
        node.http.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""").status.assert().isEqualTo(200)
        node.http.unavailable = true
        val answer = node.query(
            """{"kind":"list","filter":{"op":"aggregate-id","value":"c-1"}}""",
            model = QueryRoutes.EVENTS
        )
        answer.assertUnavailable()
        answer.body!!["detail"].asString().assert().isEqualTo("Query storage is unavailable; retry later.")
    }

    @Test
    fun `a snapshot query whose storage is down should be the retryable problem`() {
        val node = QueryNode(
            snapshots = { gateway ->
                object : QueryGateway by gateway {
                    override suspend fun count(query: CountQuery, caller: QueryCaller): CountResult =
                        throw QueryStorageUnavailableException(StorageUnavailableException("down"))
                }
            },
        )
        node.query("""{"kind":"count","filter":{"op":"match-all"}}""").assertUnavailable()
    }

    @Test
    fun `query storage and execution failure logs redact driver cause messages (#8131)`() {
        val secret = "alice.secret@example.com"
        val logger = LoggerFactory.getLogger(QueryHandler::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val driverCause = RuntimeException("ERROR: invalid input syntax for type integer: \"$secret\"")
            val unavailableNode = QueryNode(
                snapshots = { gateway ->
                    object : QueryGateway by gateway {
                        override suspend fun count(query: CountQuery, caller: QueryCaller): CountResult {
                            val storage = StorageUnavailableException("down for $secret", driverCause)
                            throw QueryStorageUnavailableException(storage)
                        }
                    }
                },
            )
            unavailableNode.query("""{"kind":"count","filter":{"op":"match-all"}}""").assertUnavailable()

            val failedWithCause = QueryNode(
                snapshots = { gateway ->
                    object : QueryGateway by gateway {
                        override suspend fun count(query: CountQuery, caller: QueryCaller): CountResult =
                            throw QueryExecutionException("The query failed.", driverCause)
                    }
                },
            )
            failedWithCause.query("""{"kind":"count","filter":{"op":"match-all"}}""").status.assert().isEqualTo(500)

            val failedNoCause = QueryNode(
                snapshots = { gateway ->
                    object : QueryGateway by gateway {
                        override suspend fun count(query: CountQuery, caller: QueryCaller): CountResult =
                            throw QueryExecutionException("The query failed.")
                    }
                },
            )
            failedNoCause.query("""{"kind":"count","filter":{"op":"match-all"}}""").status.assert().isEqualTo(500)

            appender.list.assert().hasSize(3)
            appender.list.forEach { event ->
                val rendered = event.formattedMessage + "\n" +
                    (event.throwableProxy?.let(ThrowableProxyUtil::asString).orEmpty())
                rendered.assert().doesNotContain(secret)
            }
            // Stack traces and cause class names are preserved on redacted causes.
            ThrowableProxyUtil.asString(appender.list[0].throwableProxy).assert()
                .contains(StorageUnavailableException::class.java.name)
                .contains(RuntimeException::class.java.name)
            ThrowableProxyUtil.asString(appender.list[1].throwableProxy).assert()
                .contains(RuntimeException::class.java.name)
            appender.list[2].throwableProxy.assert().isNull()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `a query failing with StorageBusyException preserves retryAfter on 503 while keeping logs redacted`() {
        val secret = "busy.secret@example.com"
        val logger = LoggerFactory.getLogger(QueryHandler::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            fun queryWith(failure: Throwable): Answer = QueryNode(
                snapshots = { gateway ->
                    object : QueryGateway by gateway {
                        override suspend fun count(query: CountQuery, caller: QueryCaller): CountResult =
                            throw failure
                    }
                },
            ).query("""{"kind":"count","filter":{"op":"match-all"}}""")

            val wrapped = queryWith(
                QueryStorageUnavailableException(
                    StorageBusyException("overloaded for $secret", retryAfter = 7.seconds),
                ),
            )
            wrapped.status.assert().isEqualTo(503)
            wrapped.headers.getFirst(HttpHeaders.RETRY_AFTER).assert().isEqualTo("7")
            wrapped.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)

            val direct = queryWith(StorageBusyException("busy for $secret", retryAfter = 50.milliseconds))
            direct.status.assert().isEqualTo(503)
            direct.headers.getFirst(HttpHeaders.RETRY_AFTER).assert().isEqualTo("1")

            listOf(
                StorageBusyException("zero", retryAfter = Duration.ZERO),
                StorageBusyException("sub-ms", retryAfter = 500.microseconds),
                StorageBusyException("none"),
            ).forEach { fallback ->
                queryWith(QueryStorageUnavailableException(fallback)).assertUnavailable()
            }

            appender.list.assert().hasSize(5)
            appender.list.forEach { event ->
                val rendered = event.formattedMessage + "\n" +
                    (event.throwableProxy?.let(ThrowableProxyUtil::asString).orEmpty())
                rendered.assert().doesNotContain(secret)
            }
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }
}
