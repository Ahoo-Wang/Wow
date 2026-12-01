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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.spi.wire.CallWires
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds

/**
 * Which call a service-mode root is (#7692): the service's own, with its causation and no request, only for a caller
 * that is this client's own service identity; every other caller's, the anonymous default and another service's
 * identity included, a request with no causation, which the peer decides for that caller.
 */
class ServiceRootKindsTest {
    data class DeliverItems(val items: List<String>)

    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private val commands: CommandClient = WowClient.builder()
        .endpoints(EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)))
        .service(SERVICE)
        .retry(RetryPolicy.of(backoff = 1.milliseconds))
        .contracts(contractOf(BOX, DeliverItems::class.java))
        .build()
        .commands

    private fun rootOf(client: CommandClient): CallWire {
        peer.reply(Reply.json(resultOf(BOX.ref(Caller.DEFAULT_TENANT, "x"))))
        runBlocking { client.wait(CommandRequest.builder(DeliverItems(emptyList())).aggregateId("x").build()) }
        return CallWires.decode(peer.taken.last().headers.getValue(WowHeaders.CALL))
    }

    @Test
    fun `this client's own service identity should send the service's own call, with no request`() {
        val root = rootOf(commands.of(Caller.ofService(SERVICE)))
        root.request.assert().isNull()
        root.causation.assert().isNotNull()
        root.operator!!.id.assert().isEqualTo("service:$SERVICE")
    }

    @Test
    fun `any other caller should send a request with no causation, the anonymous default and another service too`() {
        val callers = listOf(
            commands,
            commands.of(Caller.ofService("payment-service")),
            commands.of(Caller.of(tenantId = "t1", scope = Scope("alice"), subject = "alice")),
        )
        callers.map(::rootOf).forEach { root ->
            root.request.assert().isNotNull()
            root.causation.assert().isNull()
        }
    }

    @Test
    fun `the service's own call should act in the target it names, and a client naming no service send requests alone`() {
        val own = Caller.ofService(SERVICE, "t1").rootOf("c-1", TargetScope.of("t2", Scope("bob")), SERVICE)
        own.request.assert().isNull()
        own.tenantId.assert().isEqualTo("t2")
        Scope(own.ownerId, own.spaceId).assert().isEqualTo(Scope("bob"))
        own.operator!!.actedElsewhere.assert().isTrue()
        // A client that names no service has no identity of its own: every caller's call is a request.
        Caller.ofService(SERVICE).rootOf("c-2", null, service = null).request.assert().isNotNull()
    }

    @Test
    fun `this client's own service identity should read in a target as the service's own call there`() {
        val queries = WowClient.builder()
            .endpoints(EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)))
            .service(SERVICE)
            .retry(RetryPolicy.of(backoff = 1.milliseconds))
            .contracts(contractOf(BOX, DeliverItems::class.java))
            .build()
            .queries as HttpQueryApi
        peer.reply(Reply.json(emptyList<Any>()))
        runBlocking {
            queries.of(Caller.ofService(SERVICE, "t1"), TargetScope.of("t2", Scope("bob")))
                .snapshots(BOX).list(ListQuery(MatchAllFilter)).toList()
        }
        val root = CallWires.decode(peer.taken.last().headers.getValue(WowHeaders.CALL))
        root.request.assert().isNull()
        root.causation.assert().isNotNull()
        root.tenantId.assert().isEqualTo("t2")
        Scope(root.ownerId, root.spaceId).assert().isEqualTo(Scope("bob"))
        root.operator!!.id.assert().isEqualTo("service:$SERVICE")
    }

    private companion object {
        const val SERVICE = "basket-service"
    }
}
