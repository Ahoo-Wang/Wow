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

package me.ahoo.wow.http

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.MediaType
import org.springframework.http.codec.ServerSentEvent
import tools.jackson.databind.JsonNode
import java.time.Duration

/**
 * #7288 over an event stream: a checkout rejected with an event, under the default wait, which waits for the cart's
 * snapshot, streams the rejection at `committed` whichever reaches its wait first, the node's settlement or the
 * snapshot's signal. The order is held on the test's side: the settlement waits for the snapshot's signal to be taken,
 * or the snapshot holds its entries until the stream has ended.
 */
class RejectionEventStreamTest {
    /** While not null, the snapshot holds every entry until it completes. */
    @Volatile
    private var snapshotGate: CompletableDeferred<Unit>? = null

    private val snapshot = Subscription(
        SystemSubscriptions.SNAPSHOT,
        SubscriptionFilter(CONTEXT, setOf("cart")),
        kind = FunctionKind.SYSTEM,
    ) { snapshotGate?.await() }
    private val node = HttpNode(subscriptions = listOf(snapshot))

    @AfterEach
    fun stop(): Unit = runBlocking {
        snapshotGate?.complete(Unit)
        node.settleGate?.complete(Unit)
        node.stopSubscriptions()
    }

    private fun open(cart: String) {
        node.post("/$CONTEXT/cart/$cart/open-cart", "{}").status.assert().isEqualTo(200)
    }

    /** The events of a locked checkout of the open cart [cart], `end` left out: what the default wait streams. */
    private fun lockedCheckout(cart: String): List<ServerSentEvent<String>> {
        val events = node.client.post().uri("/$CONTEXT/cart/$cart/checkout")
            .header("X-User", "alice")
            .accept(MediaType.TEXT_EVENT_STREAM)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"note":"locked"}""")
            .exchange()
            .expectStatus().isOk
            .returnResult(EVENT)
            .responseBody
            .filter { it.event() != null || it.data() != null }
            .collectList()
            .block(Duration.ofSeconds(10))!!
        events.last().event().assert().isEqualTo("end")
        return events.dropLast(1)
    }

    /** The one result event of [events]: the rejection at `committed`, from the checkout's decide function. */
    private fun rejection(events: List<ServerSentEvent<String>>): JsonNode {
        val event = events.single()
        event.event().assert().isEqualTo("committed")
        val result = json.readTree(event.data())
        result["status"].asString().assert().isEqualTo("rejected")
        result["error"]["code"].asString().assert().isEqualTo(CART_LOCKED)
        result["version"].asInt().assert().isEqualTo(2)
        result["function"]["kind"].asString().assert().isEqualTo("command")
        result["function"]["name"].asString().assert().isEqualTo("Checkout")
        return result
    }

    @Test
    fun `the stream reads the same whichever of the settlement and the snapshot's signal comes first`(): Unit =
        runBlocking {
            node.startSubscriptions()
            open("c-1")
            open("c-2")
            node.settleGate = CompletableDeferred<Unit>().also { gate ->
                node.signalTaken = { if (it.result.ref.id == "c-1" && it.result.version == 2) gate.complete(Unit) }
            }
            val signalFirst = rejection(lockedCheckout("c-1"))
            node.settleGate = null

            snapshotGate = CompletableDeferred()
            val resultFirst = rejection(lockedCheckout("c-2"))

            listOf("status", "hop", "function", "error", "version", "results").forEach { member ->
                signalFirst[member].assert().describedAs(member).isEqualTo(resultFirst[member])
            }
        }

    private companion object {
        val EVENT = object : ParameterizedTypeReference<ServerSentEvent<String>>() {}
    }
}
