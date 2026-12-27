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

package me.ahoo.wow.spring.boot.query

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.client.AccessResolveClient
import me.ahoo.wow.client.AccessResolveException
import me.ahoo.wow.client.AccessResolveResult
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.policy.SourceAccessDecision
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spring.boot.http.NodeInternalPort
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.web.reactive.function.server.ServerRequest

class RemoteDatasetAccessSourceResolverTest {
    private val customerType = AggregateType("crm", "customer")
    private val source = QueryDatasetAccessSource(
        alias = "cust",
        aggregate = customerType,
        role = DatasetAccessSourceRole.LEFT,
        mode = DatasetJoinAccessMode.MASK_COLUMNS,
        accessColumnPrefix = "__access_cust_",
        rawAccessColumn = "__access_cust__raw",
        dependentColumns = setOf("tier"),
    )
    private val alice = Caller.of(subject = "alice", tenantId = "t1")

    @Test
    fun `RemoteDatasetAccessSourceResolver maps explicit upstream denial and missing result fail-closed`() = runTest {
        val client = mockk<AccessResolveClient>()
        val resolver = RemoteDatasetAccessSourceResolver(client)

        coEvery { client.resolve(alice, any(), any(), any()) } returns mapOf(
            customerType to AccessResolveResult.of(
                aggregate = customerType,
                authorized = false,
                denyCode = "crm.custom.denied",
                ttlSeconds = 10,
            ),
        )
        val denied = resolver.resolve(alice, source, QueryType.LIST)
        denied.authorized.assert().isFalse()
        denied.predicate.assert().isSameAs(AccessPredicate.Denied)
        denied.denyCode.assert().isEqualTo("crm.custom.denied")
        denied.undecided.assert().isFalse()

        // Upstream omitting requested aggregate fails closed with PEER_UNAVAILABLE.
        coEvery { client.resolve(alice, any(), any(), any()) } returns emptyMap()
        val missing = resolver.resolve(alice, source, QueryType.COUNT)
        missing.authorized.assert().isFalse()
        missing.predicate.assert().isSameAs(AccessPredicate.Denied)
        missing.denyCode.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        missing.undecided.assert().isTrue()

        // Explicit upstream AUTH_UNAVAILABLE means the authorizer could not decide: undecided, not denied.
        coEvery { client.resolve(alice, any(), any(), any()) } returns mapOf(
            customerType to AccessResolveResult.of(
                aggregate = customerType,
                authorized = false,
                denyCode = FrameworkCodes.AUTH_UNAVAILABLE,
                ttlSeconds = 0,
            ),
        )
        resolver.resolve(alice, source, QueryType.LIST).assert().isEqualTo(
            SourceAccessDecision(false, AccessPredicate.Denied, FrameworkCodes.AUTH_UNAVAILABLE, undecided = true),
        )
    }

    @Test
    fun `a failed question should be a denial for who the caller is and undecided for any other reason (#10683)`() =
        runTest {
            val client = mockk<AccessResolveClient>()
            val resolver = RemoteDatasetAccessSourceResolver(client)
            mapOf(
                FrameworkCodes.AUTH_UNAUTHENTICATED to false,
                FrameworkCodes.AUTH_FORBIDDEN to false,
                FrameworkCodes.AUTH_UNAVAILABLE to true,
                FrameworkCodes.PEER_UNAVAILABLE to true,
                FrameworkCodes.NODE_CLOSING to true,
                FrameworkCodes.ROUTE_NOT_FOUND to true,
                "crm.broken" to true,
            ).forEach { (code, undecided) ->
                coEvery { client.resolve(alice, any(), any(), any()) } throws
                    AccessResolveException(null, code, "failed")
                resolver.resolve(alice, source, QueryType.LIST).assert().describedAs(code)
                    .isEqualTo(SourceAccessDecision(false, AccessPredicate.Denied, code, undecided))
            }
            // Codeless proxy/mesh 401/403 (peerDecided = false) must stay undecided so LEFT sources are never masked.
            listOf(
                401 to FrameworkCodes.AUTH_UNAUTHENTICATED,
                403 to FrameworkCodes.AUTH_FORBIDDEN,
            ).forEach { (status, code) ->
                coEvery { client.resolve(alice, any(), any(), any()) } throws
                    AccessResolveException(status, code, "proxy", peerDecided = false)
                resolver.resolve(alice, source, QueryType.LIST).assert().describedAs("proxy $status")
                    .isEqualTo(SourceAccessDecision(false, AccessPredicate.Denied, code, undecided = true))
            }
        }

    @Test
    fun `asks in the target the query reads in, for the tenant its caller came from`() = runTest {
        val allowed = mapOf(
            customerType to AccessResolveResult.of(
                aggregate = customerType,
                authorized = true,
                predicate = AccessPredicate.Allowed,
                ttlSeconds = 10,
            ),
        )
        val client = mockk<AccessResolveClient>()
        coEvery { client.resolve(any(), any(), any(), any()) } returns allowed
        val resolver = RemoteDatasetAccessSourceResolver(client)

        // The query's caller acts in its target already: the target and the tenant it came from go along.
        val target = TargetScope.of("t2", Scope("bob"))
        val operator = Caller.of(subject = "root", tenantId = "t1", crossScope = true)
        val targeted = QueryTargets.DEFAULT.of(QueryModelRef.Snapshot(customerType), operator, target)
        resolver.resolve(targeted, source, QueryType.LIST).authorized.assert().isTrue()
        coVerify(exactly = 1) {
            client.resolve(operator.copyWith(tenantId = "t2", scope = Scope("bob")), any(), target, "t1")
        }

        // A plain caller, by either overload, names none and came from its own tenant.
        resolver.resolve(QueryCaller.of(alice, QueryEntry.HTTP), source, QueryType.LIST).authorized.assert().isTrue()
        resolver.resolve(alice, source, QueryType.LIST).authorized.assert().isTrue()
        coVerify(exactly = 2) { client.resolve(alice, any(), null, "t1") }
    }

    @Test
    fun `NodeInternalPort accessResolveCallerResolver handles empty, single, and fallback chains`() = runTest {
        val request = mockk<ServerRequest>()
        NodeInternalPort.accessResolveCallerResolver(emptyList(), null).resolve(request).assert().isNull()

        val firstNull = CallerResolver { null }
        val secondCaller = CallerResolver { alice }
        NodeInternalPort.accessResolveCallerResolver(listOf(firstNull), secondCaller)
            .resolve(request).assert().isEqualTo(alice)
    }

    @Test
    fun `logs AccessResolveException class at WARN without cause or body values (#11192)`() = runTest {
        val client = mockk<AccessResolveClient>()
        val resolver = RemoteDatasetAccessSourceResolver(client)
        val rootCause = IllegalArgumentException("Invalid aggregate 'hunter2token'.")
        val failure = AccessResolveException(
            status = 200,
            code = FrameworkCodes.PEER_UNAVAILABLE,
            message = "Invalid AccessResolveResult from context 'crm' (java.lang.IllegalArgumentException): " +
                "the answer lacks a field or names a value this node does not know; " +
                "the peer may be newer than this node.",
            cause = rootCause,
            peerDecided = false,
        )
        coEvery { client.resolve(alice, any(), any(), any()) } throws failure

        val logger = LoggerFactory.getLogger(RemoteDatasetAccessSourceResolver::class.java) as Logger
        val previousLevel = logger.level
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            resolver.resolve(alice, source, QueryType.LIST).assert().isEqualTo(
                SourceAccessDecision(false, AccessPredicate.Denied, FrameworkCodes.PEER_UNAVAILABLE, undecided = true),
            )
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }
        val warn = appender.list.single { it.level == Level.WARN }
        warn.formattedMessage.assert().contains("java.lang.IllegalArgumentException")
        appender.list.forEach { event ->
            event.formattedMessage.assert().doesNotContain("hunter2token")
            event.throwableProxy.assert().isNull()
        }
    }
}
