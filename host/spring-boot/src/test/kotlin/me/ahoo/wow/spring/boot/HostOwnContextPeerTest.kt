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

package me.ahoo.wow.spring.boot

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.result.CommandResult
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/**
 * An entry of `wow.peers` for a context the node serves is ignored (D484 ③): several services share one file of
 * peers, which lists each one's own context beside the others'.
 */
class HostOwnContextPeerTest {
    @Test
    fun `an entry for a context the node serves, at an address nothing listens on, should route no call`() {
        startHost("wow.peers.$BANK.url" to "http://127.0.0.1:1", "wow.peers.$BANK.timeout" to "1s").use { host ->
            val commands = host.context.getBean(CommandClient::class.java).of(Caller.ofService("host-test"))
            runBlocking { commands.wait(CommandRequest.of(OpenAccount("own"))) }.status.assert()
                .isEqualTo(CommandResult.Status.SUCCEEDED)
        }
    }

    @Test
    fun `an entry for a context the node serves, without a url, should not refuse the start`() {
        // As a shared file lists a peer that DNS finds: a setting of its own, no url.
        startHost("wow.peers.$BANK.timeout" to "5s").use { host ->
            val commands = host.context.getBean(CommandClient::class.java).of(Caller.ofService("host-test"))
            runBlocking { commands.wait(CommandRequest.of(OpenAccount("own"))) }.status.assert()
                .isEqualTo(CommandResult.Status.SUCCEEDED)
        }
    }

    @Test
    fun `an entry for a context the node serves, with contract manifest, should not refuse the start`() {
        // A shared peers file may describe this node's own context with contract: manifest for other services.
        startHost(
            "wow.peers.$BANK.url" to "http://127.0.0.1:1",
            "wow.peers.$BANK.contract" to "manifest",
        ).use { host ->
            val commands = host.context.getBean(CommandClient::class.java).of(Caller.ofService("host-test"))
            runBlocking { commands.wait(CommandRequest.of(OpenAccount("own"))) }.status.assert()
                .isEqualTo(CommandResult.Status.SUCCEEDED)
        }
    }

    @Test
    fun `an entry for a context the node serves, with datasets, should leave an absent dataset the node's to refuse`() {
        val calls = AtomicInteger()
        val peer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.use {
                    calls.incrementAndGet()
                    exchange.sendResponseHeaders(503, -1)
                }
            }
            start()
        }
        val url = "http://127.0.0.1:${peer.address.port}"
        try {
            startHost(
                "wow.peers.$BANK.url" to url,
                "wow.peers.$BANK.datasets[0]" to "*",
                // A peer of its own beside it, so that the node routes its queries at all.
                "wow.peers.warehouse.url" to url,
                "wow.peers.warehouse.contract" to "manifest",
            ).use { host ->
                val queries = host.context.getBean(NodeQueryApi::class.java).of(Caller.ofService("host-test"))
                val ledger = DatasetName.of(BANK, "ledger")
                assertThrows<IllegalArgumentException> { queries.datasets(ledger, ObjectNode::class.java) }
                    .message.assert().contains("No dataset $ledger is served.")
            }
            calls.get().assert().isEqualTo(0)
        } finally {
            peer.stop(0)
        }
    }
}
