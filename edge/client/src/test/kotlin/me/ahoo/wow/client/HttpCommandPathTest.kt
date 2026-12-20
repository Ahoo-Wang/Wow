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
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The aggregate's id in the path of a command the client sends. */
class HttpCommandPathTest {
    data class DeliverItems(val items: List<String>)

    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private fun client(mode: ClientMode) = WowClient.open(
        mode,
        EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
        contracts = contractOf(BOX, DeliverItems::class.java),
    ).commands

    /** No encoding marks such an id, so a proxy that normalizes the path would send the command to another route. */
    @Test
    fun `an id a proxy resolves away is refused as the service refuses it, and nothing is sent`() {
        listOf(".", "..").forEach { id ->
            listOf(ClientMode.Service(SERVICE), ClientMode.User(UserCredential.NONE)).forEach { mode ->
                val commands = client(mode).of(CALLER)
                listOf<suspend () -> Any>(
                    { commands.wait(CommandRequest.to(BOX.ref("t1", id), DeliverItems(emptyList()))) },
                    { commands.send(CommandRequest.to(BOX.ref("t1", id), DeliverItems(emptyList()))) },
                    { commands.stream(CommandRequest.to(BOX.ref("t1", id), DeliverItems(emptyList()))).toList() },
                ).forEach { send ->
                    val refused = assertThrows<WowProblemException> { runBlocking { send() } }
                    refused.code.assert().describedAs("$mode $id").isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
                    refused.status.assert().isEqualTo(400)
                    refused.retry.assert().isEqualTo(RetryAdvice.NONE)
                }
            }
        }
        peer.taken.assert().isEmpty()
        // A dot inside an id is the id's.
        peer.reply(Reply.json(resultOf(BOX.ref("t1", "..."), CommandResult.Status.SUCCEEDED, null)))
        runBlocking {
            client(ClientMode.Service(SERVICE)).of(CALLER)
                .wait(CommandRequest.to(BOX.ref("t1", "..."), DeliverItems(emptyList())))
        }
        peer.taken.single().path.assert().isEqualTo("/mail/box/.../deliver-items")
    }

    private companion object {
        const val SERVICE = "shop-service"
        val CALLER = Caller.of(tenantId = "t1", subject = "alice")
    }
}
