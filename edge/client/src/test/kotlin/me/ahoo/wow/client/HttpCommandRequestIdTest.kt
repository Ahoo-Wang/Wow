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
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.spi.call.DecidingCommand
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The request id of a command sent over HTTP (`Wow-Request-Id`, #11023): the JDK client writes a character outside
 * ASCII as `?`, turning distinct ids into one on the wire, and trims spaces at either end. Anything outside printable
 * ASCII, or with a space at either end, is refused before anything is sent.
 */
class HttpCommandRequestIdTest {
    data class DeliverItems(val items: List<String>)

    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private fun client(
        mode: ClientMode,
        options: WowClientOptions = WowClientOptions(),
        contracts: List<ManifestFragment> = contractOf(BOX, DeliverItems::class.java),
    ) = WowClient.open(
        mode,
        EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
        options = options,
        contracts = contracts,
    ).commands

    private data class Uncarried(
        val id: String,
        val reason: String,
        val quoted: Boolean = true,
        val forbiddenSnippet: String? = null,
    )

    @Test
    fun `a request id outside printable ASCII or bordered by a space is refused by wait, send and stream with nothing sent (#11023)`() {
        val rows = listOf(
            Uncarried("café-1", "holds U+00E9"),
            Uncarried("cafè-1", "holds U+00E8"),
            Uncarried("订单-1", "holds U+8BA2"),
            Uncarried("order-\uD83C\uDF89", "holds U+1F389"),
            Uncarried(" r-1", "begins or ends with a space"),
            Uncarried("r-1 ", "begins or ends with a space"),
            Uncarried("a\tb", "holds U+0009", quoted = false, forbiddenSnippet = "\t"),
            Uncarried("r\r\nX: y", "holds U+000D", quoted = false, forbiddenSnippet = "X: y"),
            Uncarried("a\u007Fb", "holds U+007F", quoted = false, forbiddenSnippet = "\u007F"),
            Uncarried("a\u0085b", "holds U+0085", quoted = false, forbiddenSnippet = "\u0085"),
            Uncarried("a\u2028b", "holds U+2028", quoted = false, forbiddenSnippet = "\u2028"),
            Uncarried("a\u2029b", "holds U+2029", quoted = false, forbiddenSnippet = "\u2029"),
            Uncarried("bad-\uD800", "holds U+D800", quoted = false, forbiddenSnippet = "\uD800"),
        )
        rows.forEach { row ->
            listOf(ClientMode.Service(SERVICE), ClientMode.User(UserCredential.NONE)).forEach { mode ->
                val commands = client(mode).of(CALLER)
                val request = CommandRequest.builder(BOX.ref("t1", "b-1"), DeliverItems(emptyList()))
                    .requestId(row.id)
                    .build()
                val waitException = assertThrows<CommandRejectedException> { runBlocking { commands.wait(request) } }
                val sendException = assertThrows<CommandRejectedException> { runBlocking { commands.send(request) } }
                waitException.requestId.assert().describedAs("$mode ${row.reason}").isEqualTo(row.id)
                sendException.requestId.assert().describedAs("$mode ${row.reason}").isEqualTo(row.id)
                val streamResult = runBlocking { commands.stream(request).toList() }.single()
                listOf(waitException.result, sendException.result, streamResult).forEach { result ->
                    result.status.assert().describedAs("$mode ${row.reason}").isEqualTo(CommandResult.Status.REJECTED)
                    result.hop.assert().isEqualTo(Hop.accepted("mail"))
                    result.ref.assert().isEqualTo(BOX.ref("t1", "b-1"))
                    result.requestId.assert().isEqualTo(row.id)
                    result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
                    val message = result.error!!.message
                    message.assert()
                        .contains(row.reason)
                        .contains("Wow-Request-Id")
                        .contains("Nothing was sent.")
                    if (row.quoted) {
                        message.assert().contains("The request id '${row.id}'")
                    } else {
                        message.assert().doesNotContain("The request id '")
                        row.forbiddenSnippet?.let { message.assert().doesNotContain(it) }
                    }
                }
            }
        }
        peer.taken.assert().isEmpty()
    }

    @Test
    fun `a creation with an uncarried request id names no aggregate and sends nothing (#11023)`() {
        val commands = client(ClientMode.Service(SERVICE)).of(CALLER)
        val request = CommandRequest.builder(DeliverItems(emptyList())).requestId("café-1").build()
        val rejected = assertThrows<CommandRejectedException> { runBlocking { commands.wait(request) } }
        rejected.requestId.assert().isEqualTo("café-1")
        rejected.result.ref.assert().isEqualTo(BOX.unassigned("t1"))
        rejected.result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        rejected.result.error!!.message.assert().contains("'café-1'")
        peer.taken.assert().isEmpty()
    }

    @Test
    fun `a named command to a manifest peer is refused before reading its Manifest (#11023)`() {
        val body = WowJson.mapper.createObjectNode()
        val named = NamedCommand("mail.box.DeliverItems", body)
        listOf("café-1", "订单-1").forEach { id ->
            listOf(ClientMode.Service(SERVICE), ClientMode.User(UserCredential.NONE)).forEach { mode ->
                val commands = client(
                    mode,
                    options = WowClientOptions(manifestPeers = setOf("mail")),
                    contracts = emptyList(),
                ).of(CALLER)
                val request = CommandRequest.builder(BOX.ref("t1", "b-1"), named).requestId(id).build()
                listOf(
                    assertThrows<CommandRejectedException> { runBlocking { commands.wait(request) } }.result,
                    assertThrows<CommandRejectedException> { runBlocking { commands.send(request) } }.result,
                    runBlocking { commands.stream(request).toList() }.single(),
                ).forEach { result ->
                    result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
                    result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
                    result.error!!.message.assert().contains("'$id'")
                    result.requestId.assert().isEqualTo(id)
                }
            }
        }
        peer.taken.assert().isEmpty()
    }

    @Test
    fun `an uncarried request id is refused ahead of an unsendable aggregate id and does not consume a deciding index`() {
        val commands = client(ClientMode.Service(SERVICE)).of(CALLER)
        val ref = BOX.ref("t1", "b-1")
        val bothBad = CommandRequest.builder(BOX.ref("t1", ".."), DeliverItems(emptyList()))
            .requestId("café-1")
            .wait(WaitPlan.SNAPSHOT)
            .build()
        val refused = assertThrows<CommandRejectedException> { runBlocking { commands.wait(bothBad) } }.result
        refused.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        refused.error!!.message.assert().contains("'café-1'")
        peer.taken.assert().isEmpty()

        runBlocking {
            withContext(DecidingCommand(ref, "r-deciding")) {
                assertThrows<CommandRejectedException> {
                    commands.send(CommandRequest.builder(ref, DeliverItems(emptyList())).requestId("订单-1").build())
                }
                peer.reply(Reply.json(resultOf(ref)))
                commands.send(CommandRequest.to(ref, DeliverItems(emptyList())))
            }
        }
        peer.taken.single().headers[WowHeaders.REQUEST_ID].assert()
            .isEqualTo(DecidingCommand.requestIdOf(ref.type, ref.tenantId, "r-deciding", 0))
    }

    @Test
    fun `printable ASCII request ids including internal spaces go out unchanged`() {
        val ids = listOf("r-1", "a b", "a  b", "a,b", "!#$%&'*+-.^_`|~:/@?=()[]{}")
        val ref = BOX.ref("t1", "b-1")
        val commands = client(ClientMode.Service(SERVICE)).of(CALLER)
        ids.forEach { id ->
            peer.reply(Reply.json(resultOf(ref, requestId = id)))
            runBlocking {
                commands.wait(CommandRequest.builder(ref, DeliverItems(emptyList())).requestId(id).build())
            }
        }
        peer.taken.map { it.headers[WowHeaders.REQUEST_ID] }.assert().containsExactlyElementsOf(ids)
    }

    private companion object {
        const val SERVICE = "shop-service"
        val CALLER = Caller.of(tenantId = "t1", subject = "alice")
    }
}
