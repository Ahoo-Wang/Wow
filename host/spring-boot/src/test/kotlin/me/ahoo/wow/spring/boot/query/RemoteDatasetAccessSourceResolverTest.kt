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

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.client.AccessResolveClient
import me.ahoo.wow.client.AccessResolveException
import me.ahoo.wow.client.AccessResolveResult
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.policy.SourceAccessDecision
import me.ahoo.wow.spring.boot.http.NodeInternalPort
import org.junit.jupiter.api.Test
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

        coEvery { client.resolve(alice, any()) } returns mapOf(
            customerType to AccessResolveResult.of(
                aggregate = customerType,
                authorized = false,
                denyCode = "crm.custom.denied",
                policyVersion = "v1",
                ttlSeconds = 10,
            ),
        )
        val denied = resolver.resolve(alice, source, QueryType.LIST)
        denied.authorized.assert().isFalse()
        denied.predicate.assert().isSameAs(AccessPredicate.Denied)
        denied.denyCode.assert().isEqualTo("crm.custom.denied")
        denied.undecided.assert().isFalse()

        // Upstream omitting requested aggregate fails closed with PEER_UNAVAILABLE.
        coEvery { client.resolve(alice, any()) } returns emptyMap()
        val missing = resolver.resolve(alice, source, QueryType.COUNT)
        missing.authorized.assert().isFalse()
        missing.predicate.assert().isSameAs(AccessPredicate.Denied)
        missing.denyCode.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        missing.undecided.assert().isTrue()

        // Explicit upstream AUTH_UNAVAILABLE means the authorizer could not decide: undecided, not denied.
        coEvery { client.resolve(alice, any()) } returns mapOf(
            customerType to AccessResolveResult.of(
                aggregate = customerType,
                authorized = false,
                denyCode = FrameworkCodes.AUTH_UNAVAILABLE,
                policyVersion = "v1",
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
                coEvery { client.resolve(alice, any()) } throws AccessResolveException(null, code, "failed")
                resolver.resolve(alice, source, QueryType.LIST).assert().describedAs(code)
                    .isEqualTo(SourceAccessDecision(false, AccessPredicate.Denied, code, undecided))
            }
            // Codeless proxy/mesh 401/403 (peerDecided = false) must stay undecided so LEFT sources are never masked.
            listOf(
                401 to FrameworkCodes.AUTH_UNAUTHENTICATED,
                403 to FrameworkCodes.AUTH_FORBIDDEN,
            ).forEach { (status, code) ->
                coEvery { client.resolve(alice, any()) } throws
                    AccessResolveException(status, code, "proxy", peerDecided = false)
                resolver.resolve(alice, source, QueryType.LIST).assert().describedAs("proxy $status")
                    .isEqualTo(SourceAccessDecision(false, AccessPredicate.Denied, code, undecided = true))
            }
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
}
