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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.spi.id.DerivedIds
import org.junit.jupiter.api.Test

/** The request ids of a service route call's commands (#8973): the call's, by its route, caller, id and targets. */
class RouteCallRequestsTest {
    data class Reserve(val sku: String)

    data class Release(val sku: String)

    private val mary = Caller.of(tenantId = "t1", subject = "mary")
    private val type = AggregateType("inventory", "stock")
    private val request = CommandRequest.of(Reserve("mug"), "mug", type)

    private fun reserve(id: String, sku: String = id) = CommandRequest.of(Reserve(sku), id, type)

    private fun id(request: CommandRequest<*>, index: Int = 0, target: TargetScope? = null) =
        RouteCallRequests.requestIdOf("shop.relay", "t1", "mary", target, "r-1", request, index)

    @Test
    fun `a call's commands take one id each, the same for every call of one route, caller and request id`() {
        val first = RouteCallRequests("shop.relay", mary, null, "r-1")
        val again = RouteCallRequests("shop.relay", mary, null, "r-1")
        val ids = listOf(first.next(reserve("mug")), first.next(reserve("cup")))
        listOf(again.next(reserve("mug")), again.next(reserve("cup"))).assert().isEqualTo(ids)
        ids[0].assert().isNotEqualTo(ids[1])
        ids.forEach { DerivedIds.isFrameworkRequestId(it!!).assert().isTrue() }
        ids.assert().containsExactly(id(reserve("mug")), id(reserve("cup")))
    }

    /** Commands to different targets keep their ids in any order: a handler may send them concurrently. */
    @Test
    fun `commands to different targets take the same ids in another order, one target's by its order`() {
        val first = RouteCallRequests("shop.relay", mary, null, "r-1")
        val again = RouteCallRequests("shop.relay", mary, null, "r-1")
        val sent = listOf(reserve("mug"), reserve("cup"), reserve("mug", "pear"))
        val ids = sent.map { first.next(it) }
        val reordered = sent.reversed().map { again.next(it) }.reversed()
        // Each target keeps its id; the two to one aggregate are told apart by their order alone, so they swap.
        reordered[1].assert().isEqualTo(ids[1])
        listOf(reordered[0], reordered[2]).assert().isEqualTo(listOf(ids[2], ids[0]))
        ids.assert().containsExactly(id(sent[0]), id(sent[1]), id(sent[2], index = 1))
    }

    @Test
    fun `a command no namer names is told apart by its class`() {
        CommandNamer.kindOf(Reserve("mug")).assert().isEqualTo("class:${Reserve::class.java.name}")
    }

    /** A request that names no aggregate (its body names it, or a creation) has only its class for a target. */
    @Test
    fun `requests of one class naming no aggregate are told apart by their order alone`() {
        val requests = RouteCallRequests("shop.relay", mary, null, "r-1")
        val first = CommandRequest.of(Reserve("mug"), type = type)
        val second = CommandRequest.of(Reserve("cup"), type = type)
        listOf(requests.next(first), requests.next(second)).assert()
            .containsExactly(id(first), id(second, index = 1))
        // The body is no part of it: the same command of another body at that place takes the same id.
        id(first, index = 1).assert().isEqualTo(id(second, index = 1))
    }

    @Test
    fun `another route, tenant, subject, target, request id, command target or index derives another id`() {
        val mug = reserve("mug")
        val base = id(mug)
        listOf(
            RouteCallRequests.requestIdOf("shop.pair", "t1", "mary", null, "r-1", mug, 0),
            RouteCallRequests.requestIdOf("shop.relay", "t2", "mary", null, "r-1", mug, 0),
            RouteCallRequests.requestIdOf("shop.relay", "t1", "bob", null, "r-1", mug, 0),
            RouteCallRequests.requestIdOf("shop.relay", "t1", "mary", null, "r-2", mug, 0),
            id(mug, index = 1),
            // The tenant and scope the call acts in (Wow-Scope), and the request's own.
            id(mug, target = TargetScope.of("t2", Scope("bob"))),
            id(mug, target = TargetScope.of(scope = Scope("bob"))),
            id(mug, target = TargetScope.of(scope = Scope(null, "bob"))),
            id(CommandRequest.of(Reserve("mug"), "mug", type, targetScope = TargetScope.of("t2"))),
            // Another aggregate, type or command class; an aggregate the request leaves to admission.
            id(reserve("cup", "mug")),
            id(CommandRequest.of(Reserve("mug"), "mug", AggregateType("inventory", "shelf"))),
            id(CommandRequest.of(Release("mug"), "mug", type)),
            id(CommandRequest.of(Reserve("mug"), type = type)),
            // Fields that would join alike if they were not length-prefixed.
            RouteCallRequests.requestIdOf("shop.relay1", "t", "mary", null, "r-1", mug, 0),
            DecidingCommand.requestIdOf(AggregateType("shop", "relay"), "t1", "r-1", 0),
        ).forEach { it.assert().isNotEqualTo(base) }
    }

    @Test
    fun `a caller with no subject derives no id`() {
        RouteCallRequests("shop.relay", Caller.ANONYMOUS, null, "r-1").next(request).assert().isNull()
        RouteCallRequests("shop.relay", Caller.of(tenantId = "t1"), null, "r-1").next(request).assert().isNull()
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
        RouteCallRequests("shop.relay", mary, null, "r-1").toString().assert().contains("shop.relay")
    }
}
