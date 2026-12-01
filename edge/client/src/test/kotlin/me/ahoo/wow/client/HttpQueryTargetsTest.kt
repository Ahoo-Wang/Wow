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
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.wire.RequestWire
import me.ahoo.wow.api.wire.ScopeHeader
import me.ahoo.wow.api.wire.TargetWire
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.spi.wire.CallWires
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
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

    private fun queries(mode: ClientMode) = WowClient.builder()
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
        .queries as HttpQueryApi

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

    private companion object {
        const val SERVICE = "basket-service"
    }
}
