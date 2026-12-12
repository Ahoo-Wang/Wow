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
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.spi.call.CommandNamer
import me.ahoo.wow.spi.call.RouteCallRequest
import me.ahoo.wow.spi.call.RouteCallRequests
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.wire.CallWires
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * The request id of a command a service route's call sends (#8973): the call's, marked as the framework's in service
 * mode; a new one in user mode, which has no root to mark it and whose peer refuses an unmarked one.
 */
class RouteCallRequestIdsTest {
    data class DeliverItems(val items: List<String>)

    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private val ref = BOX.ref("t1", "a b")
    private val alice = Caller.of(tenantId = "t1", scope = Scope("alice"), subject = "alice")
    private val derived = RouteCallRequests("shop.relay", alice, null, "r-1").next(deliver("mug"))!!

    private fun client(mode: ClientMode = ClientMode.Service(SERVICE)) = WowClient.open(
        mode,
        EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
        WowClientOptions(),
        contracts = contractOf(BOX, DeliverItems::class.java),
    ).commands.of(alice)

    private fun deliver(item: String) = CommandRequest.to(ref, DeliverItems(listOf(item)))

    private fun sentIds() = peer.taken.map { it.headers[WowHeaders.REQUEST_ID] }

    @Test
    fun `a service-mode command carries the call's id, marked as derived`(): Unit = runBlocking {
        peer.reply(Reply.json(resultOf(ref)))
        withContext(RouteCallRequest(derived)) { client().send(deliver("mug")) }
        sentIds().single().assert().isEqualTo(derived)
        CallWires.decode(peer.taken.single().headers.getValue(WowHeaders.CALL)).request!!.frameworkRequestId
            .assert().isTrue()
    }

    @Test
    fun `a user-mode command takes a new id, never the framework's`(): Unit = runBlocking {
        peer.reply(Reply.json(resultOf(ref)))
        withContext(RouteCallRequest(derived)) { client(ClientMode.User(UserCredential.NONE)).send(deliver("mug")) }
        val sent = sentIds().single()!!
        sent.assert().isNotEqualTo(derived)
        sent.startsWith("wow:").assert().isFalse()
    }

    @Test
    fun `the call's id is taken once, and a second command in the same context takes an id of its own`(): Unit =
        runBlocking {
            peer.reply(Reply.json(resultOf(ref)), Reply.json(resultOf(ref)))
            withContext(RouteCallRequest(derived)) {
                client().send(deliver("cup"))
                client().send(deliver("pen"))
            }
            val (first, second) = sentIds()
            first.assert().isEqualTo(derived)
            second.assert().isNotEqualTo(derived)
        }

    @Test
    fun `a command sent by name is told apart by its name, which its class does not tell`() {
        val body = WowJson.mapper.createObjectNode()
        CommandNamer.kindOf(NamedCommand("crm.member.SetPrice", body)).assert().isEqualTo("named:crm.member.SetPrice")
        CommandNamer.kindOf(DeliverItems(emptyList())).assert().isEqualTo("class:${DeliverItems::class.java.name}")
        val requests = RouteCallRequests("shop.relay", alice, null, "r-1")
        val price = CommandRequest.to(ref, NamedCommand("crm.member.SetPrice", body))
        val stock = CommandRequest.to(ref, NamedCommand("crm.member.SetStock", body))
        // Each the first of its name to the aggregate, whatever their order.
        listOf(requests.next(stock), requests.next(price)).assert().containsExactly(
            RouteCallRequests.requestIdOf("shop.relay", "t1", "alice", null, "r-1", stock, 0),
            RouteCallRequests.requestIdOf("shop.relay", "t1", "alice", null, "r-1", price, 0),
        )
    }

    private companion object {
        const val SERVICE = "basket-service"
    }
}
