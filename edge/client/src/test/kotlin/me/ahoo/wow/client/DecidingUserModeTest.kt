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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.spi.call.DecidingCommand
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * A command a decide function sends through a user-mode client (#9009): with no request id of its own it is refused
 * before it is sent, since the id derived for it is the framework's, which user mode cannot mark and the peer's public
 * port refuses unmarked; with one of its own it goes with it.
 */
class DecidingUserModeTest {
    data class DeliverItems(val items: List<String>)

    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private val ref = BOX.ref("t1", "a b")
    private val alice = Caller.of(tenantId = "t1", scope = Scope("alice"), subject = "alice")

    private fun client(mode: ClientMode = ClientMode.Service(SERVICE)) = WowClient.open(
        mode,
        EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
        WowClientOptions(),
        contracts = contractOf(BOX, DeliverItems::class.java),
    ).commands.of(alice)

    private fun user() = client(ClientMode.User(UserCredential.NONE))

    private fun deliver(item: String) = CommandRequest.to(ref, DeliverItems(listOf(item)))

    @Test
    fun `a command sent while deciding with no request id is refused before it is sent, in every call`(): Unit =
        runBlocking {
            val user = user()
            withContext(DecidingCommand(ref, "r-deciding")) {
                val refusals = listOf(
                    runCatching { user.send(deliver("mug")) },
                    runCatching { user.wait(deliver("mug")) },
                    runCatching { user.stream(deliver("mug")).toList() },
                ).map { it.exceptionOrNull() }
                refusals.forEach { it.assert().isInstanceOf(Misuse.Argument::class.java) }
                refusals.first()!!.message.assert()
                    .contains("mail.box/t1/a b, deciding request r-deciding, sends the command DeliverItems")
                    .contains("with no request id: a user-mode client")
                    .contains("a user-mode client cannot send the request id derived")
                    .contains("give it a business request id")
                    .contains("mode: service")
                // A refused call takes no index: the decision's next call takes the one every attempt gives it.
                peer.reply(Reply.json(resultOf(ref)))
                client().send(deliver("mug"))
            }
            peer.taken.map { it.headers[WowHeaders.REQUEST_ID] }.assert()
                .containsExactly(DecidingCommand.requestIdOf(ref.type, ref.tenantId, "r-deciding", 0))
        }

    @Test
    fun `a command a blocking decide function sends with no request id is refused`() {
        val user = user()
        runBlocking(DecidingCommand(ref, "r-deciding").onThread()) {
            // Its body's own runBlocking, whose context does not carry the command, finds it on the thread.
            assertThrownBy<Misuse.Argument> { runBlocking { user.send(deliver("mug")) } }
        }
        peer.taken.assert().isEmpty()
    }

    @Test
    fun `a command sent while deciding with its own request id goes with it, unmarked`(): Unit = runBlocking {
        peer.reply(Reply.json(resultOf(ref)))
        withContext(DecidingCommand(ref, "r-deciding")) {
            user().send(CommandRequest.builder(ref, DeliverItems(listOf("mug"))).requestId("order-7-mail").build())
        }
        val request = peer.taken.single()
        request.headers[WowHeaders.REQUEST_ID].assert().isEqualTo("order-7-mail")
        request.headers.containsKey(WowHeaders.CALL).assert().isFalse()
    }

    private companion object {
        const val SERVICE = "basket-service"
    }
}
