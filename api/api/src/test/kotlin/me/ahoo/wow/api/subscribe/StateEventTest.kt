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

package me.ahoo.wow.api.subscribe

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.id.Ids
import me.ahoo.wow.api.read.SubscriptionQueries
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.schedule.ScheduleRule
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes

class StateEventTest {
    private val ref = AggregateType("example", "cart").ref("tenant", "c-1")

    private fun stateEvent(
        causation: Causation? = null,
        version: Int = 3,
        commandId: String = "cmd-3",
        commandType: String = "example.cart.AddItem",
        events: List<Any> = listOf("ItemAdded"),
        positions: List<Int>? = null,
    ) = StateEvent(
        ref = ref,
        version = version,
        commandId = commandId,
        requestId = "req-3",
        commandType = commandType,
        commitTime = 42,
        events = events,
        state = mapOf("items" to 1),
        causation = causation,
        positions = positions,
    )

    @Test
    fun `a state event is identified by its commit and roots its own chain`() {
        val event = stateEvent()
        event.id.assert().isEqualTo("example.cart/tenant/c-1@3")
        event.correlationId.assert().isEqualTo("cmd-3")
        event.scope.assert().isEqualTo(Scope.NONE)
        event.headers.assert().isEmpty()
    }

    @Test
    fun `a derived commit belongs to the chain of its root command`() {
        stateEvent(Causation("root", "example.order/tenant/o-1@1")).correlationId.assert().isEqualTo("root")
    }

    @Test
    fun `a deferred state is decoded on its first read, once, and equals the same stream given its state`() {
        var decodes = 0
        val deferred = StateEvent.deferred(
            ref = ref,
            version = 3,
            commandId = "cmd-3",
            requestId = "req-3",
            commandType = "example.cart.AddItem",
            commitTime = 42,
            events = listOf("ItemAdded"),
        ) {
            decodes++
            mapOf("items" to 1)
        }
        val typed = StateTypedEvent.of<Map<String, Int>, String>(deferred, 0)
        deferred.events.assert().containsExactly("ItemAdded")
        decodes.assert().isEqualTo(0)
        typed.state.assert().isEqualTo(mapOf("items" to 1))
        deferred.state.assert().isSameAs(typed.state)
        decodes.assert().isEqualTo(1)
        deferred.assert().isEqualTo(stateEvent())
    }

    @Test
    fun `a deferred state that does not decode fails its read`() {
        val deferred = StateEvent.deferred(
            ref = ref,
            version = 3,
            commandId = "cmd-3",
            requestId = "req-3",
            commandType = "example.cart.AddItem",
            commitTime = 42,
            events = listOf("ItemAdded"),
        ) { throw IllegalStateException("not this state") }
        deferred.id.assert().isEqualTo("example.cart/tenant/c-1@3")
        assertThrownBy<IllegalStateException> { deferred.state }
    }

    @Test
    fun `a state event holds a committed stream`() {
        assertThrownBy<IllegalArgumentException> { stateEvent(version = 0) }
        assertThrownBy<IllegalArgumentException> { stateEvent(commandId = " ") }
        assertThrownBy<IllegalArgumentException> { stateEvent(commandType = "") }
        assertThrownBy<IllegalArgumentException> { stateEvent(events = emptyList()) }
    }

    @Test
    fun `stored event positions survive typed views and tell streams of the same events apart`() {
        val events = listOf("ItemAdded", "ItemChecked")
        val shifted = stateEvent(events = events, positions = listOf(1, 3))
        shifted.positionOf(0).assert().isEqualTo(1)
        shifted.positionOf(1).assert().isEqualTo(3)
        // TypedStateEvent explicitly delegates positionOf rather than falling back to the default method.
        val typed = StateTypedEvent.of<Map<String, Int>, String>(shifted, 0)
        typed.positionOf(0).assert().isEqualTo(1)
        typed.positionOf(1).assert().isEqualTo(3)
        // Without stored positions an event's position is its index; the positions are part of the stream's equality.
        val unshifted = stateEvent(events = events)
        unshifted.positionOf(0).assert().isEqualTo(0)
        unshifted.positionOf(1).assert().isEqualTo(1)
        shifted.assert().isEqualTo(stateEvent(events = events, positions = listOf(1, 3)))
        shifted.assert().isNotEqualTo(unshifted)
        // Identity positions [0, 1] normalize to null so equality matches a stream built without positions.
        val identity = stateEvent(events = events, positions = listOf(0, 1))
        identity.assert().isEqualTo(unshifted)
        identity.hashCode().assert().isEqualTo(unshifted.hashCode())
        // Invalid position lists (wrong size or negative) are refused.
        assertThrownBy<IllegalArgumentException> {
            StateEvent(ref, 3, "cmd-3", "req-3", "example.cart.AddItem", 42, listOf("A"), "s", positions = listOf(0, 1))
        }
        assertThrownBy<IllegalArgumentException> {
            StateEvent(ref, 3, "cmd-3", "req-3", "example.cart.AddItem", 42, listOf("A"), "s", positions = listOf(-1))
        }
        // An implementation that stores no positions answers with the default positionOf.
        val custom = object : StateEvent<String> {
            override val ref = this@StateEventTest.ref
            override val version = 1
            override val commandId = "c"
            override val requestId = "r"
            override val commandType = "example.cart.AddItem"
            override val commitTime = 1L
            override val events = listOf("A")
            override val state = "s"
            override val scope = Scope.NONE
            override val causation: Causation? = null
            override val headers = emptyMap<String, String>()
            override val operator = null
        }
        custom.positionOf(0).assert().isEqualTo(0)
        custom.positionOf(1).assert().isEqualTo(1)
    }

    @Test
    fun `an execution id is the idempotency key of one handler for one commit`() {
        val id = ExecutionId(ref.type.context, "cart-projection.onEvent", ref, 3)
        id.toString().assert().isEqualTo("example.cart-projection.onEvent:example.cart/tenant/c-1@3")
        id.assert().isEqualTo(ExecutionId(ref.type.context, "cart-projection.onEvent", ref, 3))
        assertThrownBy<IllegalArgumentException> { ExecutionId(ref.type.context, " ", ref, 3) }
        assertThrownBy<IllegalArgumentException> { ExecutionId(ref.type.context, "s", ref, 0) }
    }

    @Test
    fun `contexts give the execution id and a saga derives commands`() {
        val execution = ExecutionId(ref.type.context, "payment-saga.onEvent", ref, 3)
        val project = object : SubscriptionContext {
            override val executionId = execution
            override val queries: SubscriptionQueries get() = error("No queries in this test.")
        }
        val react = object : SubscriptionContext {
            override val executionId = execution
            override val queries: SubscriptionQueries get() = error("No queries in this test.")
        }
        val saga = object : SagaContext {
            override val executionId = execution
            override val ids = object : Ids {
                override fun next() = "id"

                override fun next(type: AggregateType) = "$type-id"
            }
            val recorded = mutableListOf<String>()

            override fun schedule(key: String, rule: ScheduleRule, request: CommandRequest<*>) {
                recorded += "schedule $key $rule ${request.command}"
            }

            override fun cancelSchedule(key: String, target: AggregateRef) {
                recorded += "cancel $key $target"
            }

            override val queries: SubscriptionQueries get() = error("No queries in this test.")

            override suspend fun call(request: CommandRequest<*>): CommandResult = error("No calls in this test.")
        }
        listOf(project, react, saga).map { it.executionId }.distinct().assert().containsExactly(execution)
        saga.ids.next(ref.type).assert().isEqualTo("${ref.type}-id")
        saga.schedule("remind", ScheduleRule.after(1.minutes), CommandRequest.to(ref, "Remind"))
        saga.cancelSchedule("remind", ref)
        saga.aggregateIdsHandled()
        saga.recorded.assert().containsExactly(
            "schedule remind ${ScheduleRule.After(60_000)} Remind",
            "cancel remind $ref"
        )
    }
}
