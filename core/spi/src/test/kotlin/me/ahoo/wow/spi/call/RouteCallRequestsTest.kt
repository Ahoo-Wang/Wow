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

package me.ahoo.wow.spi.call

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.spi.id.DerivedIds
import org.junit.jupiter.api.Test

/** The request ids of a service route call's commands (#8973): the call's, by its route, caller, id and their order. */
class RouteCallRequestsTest {
    data class Reserve(val sku: String)

    private val mary = Caller.of(tenantId = "t1", subject = "mary")
    private val type = AggregateType("inventory", "stock")
    private val request = CommandRequest.of(Reserve("mug"), "mug", type)

    @Test
    fun `a call's commands take their ids in order, the same for every call of one route, caller and request id`() {
        val first = RouteCallRequests("shop.relay", mary, "r-1")
        val again = RouteCallRequests("shop.relay", mary, "r-1")
        val ids = listOf(first.next(), first.next())
        listOf(again.next(), again.next()).assert().isEqualTo(ids)
        ids[0].assert().isNotEqualTo(ids[1])
        ids.forEach { DerivedIds.isFrameworkRequestId(it!!).assert().isTrue() }
        ids[0].assert().isEqualTo(RouteCallRequests.requestIdOf("shop.relay", "t1", "mary", "r-1", 0))
    }

    @Test
    fun `another route, tenant, subject, request id or index derives another id, and no decide function's`() {
        val base = RouteCallRequests.requestIdOf("shop.relay", "t1", "mary", "r-1", 0)
        listOf(
            RouteCallRequests.requestIdOf("shop.pair", "t1", "mary", "r-1", 0),
            RouteCallRequests.requestIdOf("shop.relay", "t2", "mary", "r-1", 0),
            RouteCallRequests.requestIdOf("shop.relay", "t1", "bob", "r-1", 0),
            RouteCallRequests.requestIdOf("shop.relay", "t1", "mary", "r-2", 0),
            RouteCallRequests.requestIdOf("shop.relay", "t1", "mary", "r-1", 1),
            // Fields that would join alike if they were not length-prefixed.
            RouteCallRequests.requestIdOf("shop.relay1", "t", "mary", "r-1", 0),
            DecidingCommand.requestIdOf(AggregateType("shop", "relay"), "t1", "r-1", 0),
        ).forEach { it.assert().isNotEqualTo(base) }
    }

    @Test
    fun `a caller with no subject derives no id`() {
        RouteCallRequests("shop.relay", Caller.ANONYMOUS, "r-1").next().assert().isNull()
        RouteCallRequests("shop.relay", Caller.of(tenantId = "t1"), "r-1").next().assert().isNull()
    }

    @Test
    fun `a client takes a route call's id once, after the request's own and a decide function's`(): Unit = runBlocking {
        withContext(RouteCallRequest("wow:route")) {
            val context = currentCoroutineContext()
            val named = CommandRequest.of(Reserve("mug"), "mug", type, requestId = "own")
            context.requestIdOf(named).assert().isEqualTo("own")
            context.requestIdOf(request).assert().isEqualTo("wow:route")
            // Taken: a command the sending leads to takes an id of its own.
            context.requestIdOf(request).assert().isNull()
        }
        val ref = AggregateRef(type, "t1", "mug")
        withContext(RouteCallRequest("wow:route") + DecidingCommand(ref, "deciding")) {
            currentCoroutineContext().requestIdOf(request).assert()
                .isEqualTo(DecidingCommand.requestIdOf(type, "t1", "deciding", 0))
        }
        RouteCallRequest("wow:route").toString().assert().contains("wow:route")
        RouteCallRequests("shop.relay", mary, "r-1").toString().assert().contains("shop.relay")
    }
}
