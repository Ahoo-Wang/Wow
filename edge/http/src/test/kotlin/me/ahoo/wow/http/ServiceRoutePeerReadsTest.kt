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

import kotlinx.coroutines.flow.toList
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.PeerClients
import me.ahoo.wow.client.PeerMode
import me.ahoo.wow.client.RoutedQueryApi
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.internal.InternalServer
import me.ahoo.wow.http.matrix.MatrixCallers
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.URI

/**
 * A service route's `call.queries` reading a peer's model in the target its `Wow-Scope` named (#7509, #7665): the peer
 * admits the route's caller, as the route authenticated it, by the peer's own rules. A target the calling service
 * reserves is the calling service's to grant, not the peer's: a caller without reach that names it reads it on the
 * calling service's own models, and is refused by a peer that does not reserve it.
 */
class ServiceRoutePeerReadsTest {
    private val manifest = queryManifest().let { manifest ->
        val context = manifest.contexts.single()
        manifest.copyWith(
            contexts = listOf(
                context.copyWith(
                    routes = listOf(ServiceRouteManifest("reads", route = RouteManifest("POST", "/$CONTEXT/reads"))),
                ),
            ),
        )
    }

    /** The peer P: the cart's own service, which reserves no target. */
    private val peerEngine = QueryEngine.Builder(queryManifest()).snapshots(InMemoryQueryStorage()).build()
    private val peer = HttpNode(manifest = queryManifest()) { HttpQueries.of(peerEngine, displayShared = true) }
    private val internal = InternalServer(
        peerReadRoutes(peer.manifest, peer.gateway, DeclaredServices.resolver(TENANT), peer.httpQueries, peer.reads),
    )

    @AfterEach
    fun close() {
        internal.close()
    }

    /** The service route `reads`: lists the peer's carts through `call.queries`, answering a refusal's code. */
    private val reads = object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = "reads"

        override suspend fun handle(call: RouteCall, request: RouteRequest): Any = try {
            call.queries.snapshots(cartType).list(ListQuery(MatchAllFilter)).toList()
            READ
        } catch (refused: WowProblemException) {
            refused.code
        }
    }

    /** The calling service S, which reserves the owner `(shared)` and reads the cart's context at P in service mode. */
    private val service: HttpNode = run {
        val internalUrl = URI.create("http://${internal.address}")
        val client = WowClient.builder()
            .endpoints(EndpointResolver.of(mapOf(CONTEXT to internalUrl), mapOf(CONTEXT to internalUrl)))
            .service(SERVICE)
            .contracts(listOf(ManifestFragment(CONTEXT, manifest)))
            .build()
        val engine = QueryEngine.Builder(manifest).snapshots(InMemoryQueryStorage()).build()
        val local = InProcessQueryApi(engine, ReadModels.NONE)
        val peers = PeerClients(
            modes = mapOf(CONTEXT to PeerMode.SERVICE),
            local = emptySet(),
            contracts = setOf(CONTEXT),
            service = lazyOf(client),
            user = lazyOf(client),
            defaultMode = PeerMode.SERVICE,
            serviceName = SERVICE,
        )
        HttpNode(
            manifest = manifest,
            callers = MatrixCallers.resolver,
            tenants = TenantPolicy.CALLERS.withReserved(listOf(SHARED)),
            serviceRoutes = ServiceRoutes(listOf(reads), queries = RoutedQueryApi(local, peers, emptySet())),
        ) { HttpQueries.NONE }
    }

    private fun read(caller: String): String {
        val answer = service.post(
            "/$CONTEXT/reads",
            body = null,
            user = null,
            headers = mapOf(MatrixCallers.HEADER to caller, WowHeaders.SCOPE to "owner=\"(shared)\""),
        )
        answer.status.assert().describedAs(answer.body.toString()).isEqualTo(200)
        return answer.body!!.asString()
    }

    @Test
    fun `a target the calling service reserves should not reach a peer that does not, for a caller without reach`() {
        // The calling service admits alice's route call, since it reserves the target; the peer, which does not,
        // admits alice as the caller she is, without reach, and refuses her.
        read("alice").assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        // A caller that may act across scopes reads there at the peer.
        read("admin").assert().isEqualTo(READ)
    }

    private companion object {
        const val SERVICE = "basket-service"
        const val READ = "read"
        val SHARED = TargetScope.of(scope = Scope("(shared)"))
    }
}
