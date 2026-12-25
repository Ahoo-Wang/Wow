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

package me.ahoo.wow.kernel.route

import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.spi.call.RouteCallRequests
import me.ahoo.wow.spi.call.RouteCommandNames
import me.ahoo.wow.spi.call.requestIdOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList

/** A route call's commands: in the call's target, and under the call's request ids (#8973). */
class RouteCallCommandsTest {
    data class Reserve(val sku: String)

    private val stock = AggregateType("inventory", "stock")
    private val mary = Caller.of(tenantId = "t1", scope = Scope("mary"), subject = "mary")
    private val billing = Caller.ofService("billing", "ops")
    private val target = TargetScope.of("t2", Scope("bob"))

    /** What the node's client was given: the caller, the request, and the id a Wow client would send it under. */
    private val sent = CopyOnWriteArrayList<Triple<Caller?, CommandRequest<*>, String?>>()

    private inner class Recording(private val caller: Caller? = null) : CommandClient {
        override fun of(caller: Caller): CommandClient = Recording(caller)
        override suspend fun send(request: CommandRequest<*>): CommandResult = record(request)
        override suspend fun wait(request: CommandRequest<*>): CommandResult = record(request)
        override fun stream(request: CommandRequest<*>): Flow<CommandResult> = flow { emit(record(request)) }
        override fun toString(): String = "the node's commands"

        private suspend fun record(request: CommandRequest<*>): CommandResult {
            sent += Triple(caller, request, currentCoroutineContext().requestIdOf(request))
            return mockk(relaxed = true)
        }
    }

    private fun reserve(sku: String) = CommandRequest.of(Reserve(sku), sku, stock)

    @Test
    fun `without the call's request ids, a call's commands keep their target and take no id`(): Unit = runBlocking {
        val commands = RouteCallCommands.of(Recording(), mary, target)
        commands.wait(reserve("mug"))
        commands.stream(reserve("cup")).toList()
        // Another caller is the node's client of it, as it is anywhere.
        commands.of(billing).wait(reserve("pen"))
        sent.map { it.third }.assert().containsExactly(null, null, null)
        sent.map { it.second.targetScope }.assert().containsExactly(target, target, null)
        sent.map { it.first }.assert().containsExactly(mary, mary, billing)
        commands.toString().assert().contains("the node's commands")
        // In the caller's own scope, the call's commands are the node's client of the caller.
        RouteCallCommands.of(Recording(), mary, target = null).toString().assert().isEqualTo("the node's commands")
    }

    private val names = RouteCommandNames { _, _ -> "inventory.stock.Reserve" }

    private fun id(request: CommandRequest<*>, index: Int = 0, target: TargetScope? = null) =
        RouteCallRequests.requestIdOf("shop.relay", "t1", "mary", target, "r-1", request, index, names)

    @Test
    fun `with them, every command takes the call's next id, whichever caller it is sent as`(): Unit = runBlocking {
        val requests = RouteCallRequests("shop.relay", mary, target, "r-1", names)
        val commands = RouteCallCommands.of(Recording(), mary, target, requests)
        commands.send(reserve("mug"))
        commands.of(billing).wait(reserve("cup"))
        commands.of(billing).of(billing).stream(reserve("pen")).toList()
        commands.of(mary).wait(CommandRequest.of(Reserve("own"), "own", stock, requestId = "own"))
        sent.map { it.third }.assert().containsExactly(
            id(reserve("mug"), target = target),
            id(reserve("cup"), target = target),
            id(reserve("pen"), target = target),
            "own",
        )
        sent.map { it.first }.assert().containsExactly(mary, billing, billing, mary)
    }

    /** A handler's commands to different targets, sent in another order or concurrently, keep their ids (#8973). */
    @Test
    fun `a call retried with its commands in another order sends each under its first id`(): Unit = runBlocking {
        val first = RouteCallCommands.of(
            Recording(),
            mary,
            null,
            RouteCallRequests("shop.relay", mary, null, "r-1", names)
        )
        first.wait(reserve("mug"))
        first.wait(reserve("cup"))
        val again = RouteCallCommands.of(
            Recording(),
            mary,
            null,
            RouteCallRequests("shop.relay", mary, null, "r-1", names)
        )
        listOf(async { again.wait(reserve("cup")) }, async { again.wait(reserve("mug")) }).awaitAll()
        sent.size.assert().isEqualTo(4)
        for (aggregate in listOf("mug", "cup")) {
            sent.filter { it.second.aggregateId == aggregate }.map { it.third }.assert()
                .containsExactly(id(reserve(aggregate)), id(reserve(aggregate)))
        }
    }

    @Test
    fun `a stream the client refuses at once is refused when it is asked for, not when it is collected`() {
        val refusing = object : CommandClient by Recording() {
            override fun of(caller: Caller): CommandClient = this
            override fun stream(request: CommandRequest<*>): Flow<CommandResult> = error("refused at once")
        }
        val commands = RouteCallCommands.of(
            refusing,
            mary,
            null,
            RouteCallRequests("shop.relay", mary, null, "r-1", names)
        )
        assertThrows<IllegalStateException> { commands.stream(reserve("mug")) }.message.assert()
            .isEqualTo("refused at once")
    }

    @Test
    fun `a stream collected again sends its request again under the same id`(): Unit = runBlocking {
        val commands = RouteCallCommands.of(
            Recording(),
            mary,
            null,
            RouteCallRequests("shop.relay", mary, null, "r-1", names)
        )
        val stream = commands.stream(reserve("mug"))
        stream.toList()
        stream.toList()
        sent.map { it.third }.assert().containsExactly(id(reserve("mug")), id(reserve("mug")))
    }
}
