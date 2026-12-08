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

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.MinVersionNotReachedException
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.read.SubscriptionQueries
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.RequestWire
import me.ahoo.wow.api.wire.ScopeHeader
import me.ahoo.wow.api.wire.TargetWire
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.spi.read.TenantQueryApi
import me.ahoo.wow.spi.wire.CallWires
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.milliseconds

/**
 * A read of a peer in a target scope ([HttpQueryApi.of] a target, #7665): the target reaches the peer, whose read side
 * decides it as it decides a `Wow-Scope` on its own routes, in service mode beside the caller's own root (#7509) and in
 * user mode as `Wow-Scope`.
 */
class HttpQueryTargetsTest {
    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private val admin = Caller.of(tenantId = "t1", scope = Scope("admin"), subject = "admin", crossScope = true)

    private val target = TargetScope.of("t2", Scope("bob"))

    private fun queries(mode: ClientMode): QueryApi = WowClient.builder()
        .endpoints(EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)))
        .apply {
            when (mode) {
                is ClientMode.Service -> service(checkNotNull(mode.service))
                is ClientMode.User -> user(mode.credential)
            }
        }
        .retry(RetryPolicy.of(backoff = 1.milliseconds))
        .contracts(contractOf(BOX, HttpCommandTargetsTest.DeliverItems::class.java))
        .build()
        .queries

    private fun listed(queries: Queries): Map<String, String> {
        peer.reply(Reply.json(emptyList<Any>()))
        runBlocking { queries.snapshots(BOX).list(ListQuery(MatchAllFilter)).toList() }
        return peer.taken.last().headers
    }

    @Test
    fun `a service-mode read in a target should assert the caller's own root, and the target and its reach apart`() {
        val headers = listed(queries(ClientMode.Service(SERVICE)).of(admin, target))
        val root = CallWires.decode(headers.getValue(WowHeaders.CALL))
        root.tenantId.assert().isEqualTo("t1")
        Scope(root.ownerId, root.spaceId).assert().isEqualTo(Scope("admin"))
        root.operator.assert().isEqualTo(Operator.of("admin", "t1", actedElsewhere = true))
        root.request.assert().isEqualTo(RequestWire(crossScope = true, target = TargetWire("t2", "bob")))
        headers.containsKey(WowHeaders.SCOPE).assert().isFalse()
    }

    @Test
    fun `a service-mode read in no target should assert the caller's reach alone`() {
        val headers = listed(queries(ClientMode.Service(SERVICE)).of(admin))
        val root = CallWires.decode(headers.getValue(WowHeaders.CALL))
        root.request.assert().isEqualTo(RequestWire(crossScope = true, target = null))
        root.operator!!.actedElsewhere.assert().isFalse()
    }

    @Test
    fun `a user-mode read in a target should send it as Wow-Scope, with the forwarded credential`() {
        val user = queries(ClientMode.User(UserCredential.FORWARDED))
        val headers = runBlocking {
            withContext(ForwardedHeaders(mapOf("Authorization" to "Bearer user"))) {
                peer.reply(Reply.json(emptyList<Any>()))
                user.of(admin, target).snapshots(BOX).list(ListQuery(MatchAllFilter)).toList()
                peer.taken.last().headers
            }
        }
        ScopeHeader.parse(headers.getValue(WowHeaders.SCOPE)).assert().isEqualTo(target)
        headers.containsKey(WowHeaders.CALL).assert().isFalse()
    }

    @Test
    fun `a user-mode read in a tenant alone should send the scope it reads in, and one naming nothing no Wow-Scope`() {
        val user = queries(ClientMode.User(UserCredential.FORWARDED))
        fun scopeOf(target: TargetScope, caller: Caller = admin): String? = runBlocking {
            withContext(ForwardedHeaders(mapOf("Authorization" to "Bearer user"))) {
                peer.reply(Reply.json(emptyList<Any>()))
                user.of(caller, target).snapshots(BOX).list(ListQuery(MatchAllFilter)).toList()
                peer.taken.last().headers[WowHeaders.SCOPE]
            }
        }
        // The caller's own owner and space beside a tenant alone, which a node of the release before reads alike (#7498).
        scopeOf(TargetScope.of("t2")).assert().isEqualTo("tenant=\"t2\", owner=\"admin\"")
        scopeOf(TargetScope.of("t2"), Caller.of(tenantId = "t1", subject = "ops", crossScope = true))
            .assert().isEqualTo("tenant=\"t2\"")
        val inSpace = Caller.of(tenantId = "t1", scope = Scope(spaceId = "s1"), subject = "ops", crossScope = true)
        scopeOf(TargetScope.of("t2"), inSpace).assert().isEqualTo("tenant=\"t2\", space=\"s1\"")
        scopeOf(TargetScope.of()).assert().isNull()
    }

    @Test
    fun `a user-mode read should drop its caller's own tenant alone, and keep it named beside a scope`() {
        val user = queries(ClientMode.User(UserCredential.FORWARDED))
        fun scopeOf(target: TargetScope): String? = runBlocking {
            withContext(ForwardedHeaders(mapOf("Authorization" to "Bearer user"))) {
                peer.reply(Reply.json(emptyList<Any>()))
                user.of(admin, target).snapshots(BOX).list(ListQuery(MatchAllFilter)).toList()
                peer.taken.last().headers[WowHeaders.SCOPE]
            }
        }
        // The node resolves its own caller from the credential, whose scope may not be the client's caller's: its own
        // tenant alone is no target, written out in no scope. Beside a scope it names the target as admission reads
        // it, a reserved one naming the caller's own tenant included.
        scopeOf(TargetScope.of("t1")).assert().isNull()
        scopeOf(TargetScope.of("t1", Scope("bob"))).assert().isEqualTo("tenant=\"t1\", owner=\"bob\"")
        scopeOf(TargetScope.of("t1", Scope.NONE)).assert().isEqualTo("tenant=\"t1\", owner=?0, space=?0")
    }

    @Test
    fun `state reads by id in a target should send the target and name the target tenant on min-version conflicts`() {
        val user = queries(ClientMode.User(UserCredential.FORWARDED))
        runBlocking {
            withContext(ForwardedHeaders(mapOf("Authorization" to "Bearer user"))) {
                peer.reply(
                    Reply.problem(404, mapOf("code" to FrameworkCodes.AGGREGATE_NOT_FOUND, "detail" to "missing"))
                )
                user.of(admin, target).snapshots(BOX).state("b-1").assert().isNull()
                ScopeHeader.parse(peer.taken.last().headers.getValue(WowHeaders.SCOPE)).assert().isEqualTo(target)

                peer.reply(
                    Reply.problem(
                        409,
                        mapOf(
                            "code" to FrameworkCodes.QUERY_MIN_VERSION_NOT_REACHED,
                            "detail" to "lag",
                            "version" to 2,
                        ),
                    ),
                )
                val conflict = assertThrows<MinVersionNotReachedException> {
                    user.of(admin, target).snapshots(BOX).state("b-1", 5)
                }
                conflict.ref.assert().isEqualTo(BOX.ref("t2", "b-1"))
                conflict.minVersion.assert().isEqualTo(5)
                conflict.version.assert().isEqualTo(2)

                // A target without a tenant keeps the caller's own tenant on the ref.
                peer.reply(
                    Reply.problem(
                        409,
                        mapOf(
                            "code" to FrameworkCodes.QUERY_MIN_VERSION_NOT_REACHED,
                            "detail" to "lag",
                            "version" to 1,
                        ),
                    ),
                )
                val sameTenant = assertThrows<MinVersionNotReachedException> {
                    user.of(admin, TargetScope.of(scope = Scope("bob"))).snapshots(BOX).state("b-2", 3)
                }
                sameTenant.ref.assert().isEqualTo(BOX.ref("t1", "b-2"))
            }
        }
    }

    @Test
    fun `RoutedQueryApi should route of(caller, target), of(caller) and revealed() across local and peer contexts`() {
        val local = mockk<TenantQueryApi>(relaxed = true)
        val localTarget = mockk<Queries>(relaxed = true)
        val localPlain = mockk<Queries>(relaxed = true)
        val pinned = mockk<SubscriptionQueries>(relaxed = true)
        every { local.of(admin, target) } returns localTarget
        every { local.of(admin) } returns localPlain
        every { local.tenant("t1") } returns pinned
        every { pinned.revealed() } returns pinned

        val serviceClient = WowClient.builder()
            .endpoints(EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)))
            .service(SERVICE)
            .retry(RetryPolicy.of(backoff = 1.milliseconds))
            .contracts(contractOf(BOX, HttpCommandTargetsTest.DeliverItems::class.java))
            .build()
        val peers = PeerClients(
            modes = mapOf("mail" to PeerMode.SERVICE),
            local = emptySet(),
            contracts = setOf("mail"),
            service = lazyOf(serviceClient),
            user = lazyOf(serviceClient),
            defaultMode = PeerMode.SERVICE,
            serviceName = SERVICE,
        )
        val routed = RoutedQueryApi(local, peers, emptySet())
        val localType = AggregateType("local", "item")

        // Local models delegate to local.of(caller, target) and local.of(caller).
        routed.of(admin, target).snapshots(localType).assert().isSameAs(localTarget.snapshots(localType))
        routed.of(admin).snapshots(localType).assert().isSameAs(localPlain.snapshots(localType))

        // Peer models send target via QueryApi.of(caller, target), plain via of(caller), and revealed via HttpQueryApi.
        val targetedHeaders = listed(routed.of(admin, target))
        CallWires.decode(targetedHeaders.getValue(WowHeaders.CALL)).request!!.target
            .assert().isEqualTo(TargetWire("t2", "bob"))
        val plainHeaders = listed(routed.of(admin))
        CallWires.decode(plainHeaders.getValue(WowHeaders.CALL)).request!!.target.assert().isNull()
        val revealedHeaders = listed(routed.tenant("t1").revealed())
        revealedHeaders[WowHeaders.REVEAL].assert().isEqualTo(WowHeaders.REVEAL_DISPLAY)

        // A peer client whose queries are not HttpQueryApi still fails closed on revealed().
        val fakeClient = mockk<WowClient> { every { queries } returns mockk<QueryApi>(relaxed = true) }
        val fakePeers = PeerClients(
            modes = mapOf("mail" to PeerMode.SERVICE),
            local = emptySet(),
            contracts = setOf("mail"),
            service = lazyOf(fakeClient),
            user = lazyOf(fakeClient),
            defaultMode = PeerMode.SERVICE,
            serviceName = SERVICE,
        )
        assertThrows<IllegalStateException> {
            RoutedQueryApi(local, fakePeers, emptySet()).tenant("t1").revealed().snapshots(BOX)
        }.message.assert().contains("cannot ask it to reveal")
    }

    @Test
    fun `RoutedQueryApi should read a call's local models over a plain local API as the caller in the target (#8454)`() {
        val local = mockk<NodeQueryApi>()
        val targeted = mockk<Queries>(relaxed = true)
        every { local.of(admin, target) } returns targeted
        val peers = PeerClients(
            modes = emptyMap(),
            local = emptySet(),
            contracts = emptySet(),
            service = lazy { error("no peer is read") },
            user = lazy { error("no peer is read") },
            defaultMode = PeerMode.SERVICE,
            serviceName = SERVICE,
        )
        val localType = AggregateType("local", "item")
        // Never as the acting copy, which would carry neither the target nor the caller's own tenant: the plain API
        // is not asked of(acting) at all (a strict mock refuses it).
        val acting = admin.copyWith(tenantId = "t2", scope = Scope("bob"))
        RoutedQueryApi(local, peers, emptySet()).of(admin, acting, target).snapshots(localType)
            .assert().isSameAs(targeted.snapshots(localType))
    }

    private companion object {
        const val SERVICE = "basket-service"
    }
}
