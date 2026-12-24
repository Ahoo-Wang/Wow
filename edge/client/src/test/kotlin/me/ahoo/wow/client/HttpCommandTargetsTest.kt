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

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.wire.RequestWire
import me.ahoo.wow.api.wire.TargetWire
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.spi.wire.CallWires
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What the HTTP client sends of a request's target (D483 ⑤): a scope it names replaces the caller's, a tenant alone
 * keeps the caller's own scope, and a target tenant that is the caller's own targets nothing. And that what a request
 * says itself goes out once, over what the caller's credential forwards (#10682).
 */
class HttpCommandTargetsTest {
    data class DeliverItems(val items: List<String>)

    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private val alice = Caller.of(tenantId = "t1", scope = Scope("alice"), subject = "alice", crossScope = true)

    private fun client(mode: ClientMode, caller: Caller = alice) = WowClient.open(
        mode,
        EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
        WowClientOptions(retry = RetryPolicy.of(backoff = 1.milliseconds)),
        contracts = contractOf(BOX, DeliverItems::class.java),
    ).commands.of(caller)

    private fun request(target: TargetScope) =
        CommandRequest.builder(DeliverItems(emptyList())).aggregateId("x").targetScope(target).build()

    private fun userMode(target: TargetScope, caller: Caller = alice): Map<String, String> {
        peer.reply(Reply.json(resultOf(BOX.ref("t1", "x"))))
        runBlocking {
            withContext(ForwardedHeaders(mapOf("Authorization" to "Bearer user"))) {
                client(ClientMode.User(UserCredential.FORWARDED), caller).wait(request(target))
            }
        }
        return peer.taken.last().headers
    }

    @Test
    fun `a user-mode target naming only a scope should write it, in the caller's own tenant`() {
        userMode(TargetScope.of(scope = Scope("bob")))[WowHeaders.SCOPE].assert().isEqualTo("owner=\"bob\"")
    }

    @Test
    fun `a user-mode target should write the scope it acts in, which a node of the release before reads alike`() {
        // A tenant alone acts in the caller's own scope: each member the caller has, beside it (#7498).
        userMode(TargetScope.of("t2"))[WowHeaders.SCOPE].assert().isEqualTo("tenant=\"t2\", owner=\"alice\"")
        val both = Caller.of(tenantId = "t1", scope = Scope("alice", "s1"), subject = "alice", crossScope = true)
        userMode(TargetScope.of("t2"), both)[WowHeaders.SCOPE].assert()
            .isEqualTo("tenant=\"t2\", owner=\"alice\", space=\"s1\"")
        // A caller with no owner and no space writes the tenant alone, which both releases read as that.
        val none = Caller.of(tenantId = "t1", subject = "ops", crossScope = true)
        userMode(TargetScope.of("t2"), none)[WowHeaders.SCOPE].assert().isEqualTo("tenant=\"t2\"")
        userMode(TargetScope.of("t2", Scope.NONE))[WowHeaders.SCOPE].assert()
            .isEqualTo("tenant=\"t2\", owner=?0, space=?0")
        // #7700.
        userMode(TargetScope.of(scope = Scope("张三")))[WowHeaders.SCOPE].assert()
            .isEqualTo("owner=%\"%e5%bc%a0%e4%b8%89\"")
        // A target that names nothing is none: no header, as the query client writes none.
        userMode(TargetScope.of()).containsKey(WowHeaders.SCOPE).assert().isFalse()
    }

    @Test
    fun `a user-mode target naming the caller's own tenant alone should target nothing`() {
        userMode(TargetScope.of("t1")).containsKey(WowHeaders.SCOPE).assert().isFalse()
    }

    @Test
    fun `what a user-mode request says itself should go out once, whatever its credential forwards`(): Unit =
        runBlocking {
            peer.reply(Reply.problem(503, mapOf("code" to "wow.command.unknown")))
            val sent = CommandRequest.builder(BOX.ref("t1", "x"), DeliverItems(emptyList()))
                .wait(WaitPlan.COMMITTED.within(3.seconds))
                .targetTenant("t2")
                .expectedVersion(2)
                .requestId("mine")
                .build()
            val said = mapOf(
                WowHeaders.REQUEST_ID to "mine",
                WowHeaders.WAIT to "committed",
                WowHeaders.WAIT_TIMEOUT to "3s",
                WowHeaders.SCOPE to "tenant=\"t2\", owner=\"alice\"",
                WowHeaders.IF_MATCH to "\"2\"",
            )
            val forwarded = said.mapValues { "the incoming one" } + ("CoSec-App-Id" to "console")
            val failure = withContext(ForwardedHeaders(forwarded)) {
                caught<WowProblemException> { client(ClientMode.User(UserCredential.FORWARDED)).wait(sent) }
            }
            val headers = peer.taken.first().headers
            forwarded.keys.associateWith { headers[it] }.assert().isEqualTo(said + ("CoSec-App-Id" to "console"))
            // The id the peer took is the one the exception names.
            failure.requestId.assert().isEqualTo("mine")
        }

    @Test
    fun `a service-mode target naming only a scope should assert it beside the caller's own root, acting elsewhere`(): Unit =
        runBlocking {
            peer.reply(Reply.json(resultOf(BOX.ref("t1", "x"))))
            client(ClientMode.Service(SERVICE)).wait(request(TargetScope.of(scope = Scope("bob"))))
            val root = CallWires.decode(peer.taken.single().headers.getValue(WowHeaders.CALL))
            root.tenantId.assert().isEqualTo("t1")
            Scope(root.ownerId, root.spaceId).assert().isEqualTo(Scope("alice"))
            root.operator!!.actedElsewhere.assert().isTrue()
            root.request.assert().isEqualTo(RequestWire(crossScope = true, target = TargetWire(null, "bob")))
        }

    @Test
    fun `a service-mode target naming the caller's own tenant alone should target nothing, as in user mode`(): Unit =
        runBlocking {
            peer.reply(Reply.json(resultOf(BOX.ref("t1", "x"))))
            client(ClientMode.Service(SERVICE)).wait(request(TargetScope.of("t1")))
            val root = CallWires.decode(peer.taken.single().headers.getValue(WowHeaders.CALL))
            root.request.assert().isEqualTo(RequestWire(crossScope = true, target = null))
            root.operator!!.actedElsewhere.assert().isFalse()
        }

    private companion object {
        const val SERVICE = "basket-service"
    }
}
