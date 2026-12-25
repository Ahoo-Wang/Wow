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
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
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

    /**
     * No encoding keeps a proxy from resolving such an id away and sending the command to another route or aggregate. It
     * is refused as the service refuses it: `send` and `wait` throw the rejection, `stream` emits it.
     */
    @Test
    fun `an id a proxy resolves away is rejected as by the service, and nothing is sent`() {
        listOf(".", "..", "a/../b", "..;x", "a\\.", "\uD800").forEach { id ->
            listOf(ClientMode.Service(SERVICE), ClientMode.User(UserCredential.NONE)).forEach { mode ->
                val commands = client(mode).of(CALLER)
                val request = CommandRequest.to(BOX.ref("t1", id), DeliverItems(emptyList()))
                listOf(
                    assertThrows<CommandRejectedException> { runBlocking { commands.wait(request) } }.result,
                    assertThrows<CommandRejectedException> { runBlocking { commands.send(request) } }.result,
                    runBlocking { commands.stream(request).toList() }.single(),
                ).forEach { result ->
                    result.status.assert().describedAs("$mode $id").isEqualTo(CommandResult.Status.REJECTED)
                    result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
                    result.ref.assert().isEqualTo(BOX.ref("t1", id))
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

    @Test
    fun `path segment acceptance should match the shared cross-language table`() {
        val table = ClientJson.mapper.readTree(javaClass.getResource("/path-segments.json")!!.readText())
        val cases = table["cases"].values()
        cases.assert().isNotEmpty()
        cases.forEach { row ->
            val what = row["what"].asString()
            val value = row["value"].asString()
            val allowed = row["allowed"].asBoolean()
            (HttpTransport.unsendable(value) == null).assert().describedAs(what).isEqualTo(allowed)
        }
        (HttpTransport.unsendable("\uD800") == null).assert().describedAs("unpaired surrogate").isFalse()
    }

    private companion object {
        const val SERVICE = "shop-service"
        val CALLER = Caller.of(tenantId = "t1", subject = "alice")
    }
}
