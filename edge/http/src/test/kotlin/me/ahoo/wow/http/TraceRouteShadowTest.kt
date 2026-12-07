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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.copyWith
import org.junit.jupiter.api.Test

/**
 * Verifies #7929: state and state-trace reads are mounted ahead of command routes so a state trace request is always
 * answered by the trace, never dispatching a command.
 */
class TraceRouteShadowTest {
    @Test
    fun `a state trace request is answered by the trace, whatever route a command of the Manifest declares`() {
        val manifest = cartManifest().let { manifest ->
            manifest.copyWith(
                contexts = manifest.contexts.map { context ->
                    context.copyWith(
                        aggregates = context.aggregates.map { aggregate ->
                            aggregate.copyWith(
                                commands = aggregate.commands.map { command ->
                                    if (command.name != "Checkout") {
                                        command
                                    } else {
                                        command.copyWith(
                                            routes = command.routes +
                                                RouteManifest(QueryRoutes.GET, "/shop/cart/{id}/state/trace"),
                                        )
                                    }
                                },
                            )
                        },
                    )
                },
            )
        }
        val node = HttpNode(manifest = manifest)
        node.post("/shop/cart/c-1/open-cart", """{"note":"a"}""").status.assert().isEqualTo(200)
        val decided = node.commands.size
        val trace = node.get("/shop/cart/c-1/state/trace")
        trace.status.assert().describedAs("the status of a state trace request").isEqualTo(200)
        trace.body!!.has("commits").assert().describedAs("the trace of the cart, as its commits").isTrue()
        node.commands.size.assert().describedAs("the commands the node decided, the trace aside").isEqualTo(decided)
    }
}
