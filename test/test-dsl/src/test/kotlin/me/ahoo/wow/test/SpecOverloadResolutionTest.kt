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

package me.ahoo.wow.test

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.schedule.ScheduleJob
import org.junit.jupiter.api.DynamicContainer
import org.junit.jupiter.api.DynamicNode
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.time.Duration.Companion.hours

/**
 * Compile-time and runtime regression tests verifying unambiguous Kotlin overload resolution for top-level spec
 * entry points (`sagaSpec`, `sagaSpecTests`, `aggregateSpec`, `aggregateSpecTests`, `scheduleSpec`,
 * `scheduleSpecTests`) across positional `block`, named `block`, trailing lambda, and optional-parameter forms
 * (#9511).
 */
class SpecOverloadResolutionTest {
    private data class Place(val item: String)
    private data class Placed(val item: String)
    private data class Reserve(val item: String)
    private data class TickRun(val slot: Long)

    private class OrderState {
        var item: String = ""
    }

    private val order = aggregate<OrderState>("shop", "order") {
        initial { OrderState() }
        decide<Place>(Creation.REQUIRED) { _, body -> Decision.events(Placed(body.item)) }
        evolve<Placed> { item = it.item }
    }

    private val orderType: AggregateType = order.type
    private val stockType: AggregateType = AggregateType("shop", "stock")

    private val sagaHandlers: List<ProcessorBinding<*>> = listOf(
        ProcessorBinding.saga<OrderState>(
            "OrderSaga",
            "onPlaced",
            OrderState::class.java,
            derives = listOf(Reserve::class.java),
        ) { event, _ ->
            val item = event.events.filterIsInstance<Placed>().single().item
            listOf(CommandRequest.to(stockType.ref(event.ref.tenantId, "s-1"), Reserve(item)))
        },
    )

    private val scheduleHandlers: List<ProcessorBinding<*>> = listOf(
        ProcessorBinding.schedule(
            "BillingSaga",
            "onHourly",
            ScheduleJob("hourly", ScheduleRule.Cron("0 0 * * * *"), JobScope.TENANT),
            context = "billing",
            derives = listOf(TickRun::class.java),
        ) { tick, _ ->
            listOf(CommandRequest.to(stockType.ref(tick.tenantId, "s-1"), TickRun(tick.slot)))
        },
    )

    private fun placedEvent(tenant: String = "acme", id: String = "o-1", item: String = "apple"): StateEvent<OrderState> =
        stateEvent(orderType.ref(tenant, id), OrderState().apply { this.item = item }, Placed(item))

    @Test
    fun `sagaSpec resolves all 2-arg and 3-arg call forms unambiguously`() {
        val fixed = mapOf(stockType to "shared")
        var defaultRuns = 0
        var fixedRuns = 0

        val defaultBlock: ProcessorSpec.() -> Unit = {
            whenEvent(placedEvent()) {
                expectCommand(Reserve("apple"), to = stockType.ref("acme", "s-1"))
                defaultRuns++
            }
        }
        val fixedBlock: ProcessorSpec.() -> Unit = {
            whenEvent(placedEvent()) {
                expectCommand(Reserve("apple"), to = stockType.ref("shared", "s-1"))
                fixedRuns++
            }
        }

        // 2-arg forms
        sagaSpec(sagaHandlers) { defaultBlock() }
        sagaSpec(sagaHandlers, defaultBlock)
        sagaSpec(sagaHandlers, block = defaultBlock)

        // 3-arg forms
        sagaSpec(sagaHandlers, fixed) { fixedBlock() }
        sagaSpec(sagaHandlers, fixedTenants = fixed) { fixedBlock() }
        sagaSpec(sagaHandlers, fixed, fixedBlock)
        sagaSpec(sagaHandlers, fixedTenants = fixed, block = fixedBlock)

        defaultRuns.assert().isEqualTo(3)
        fixedRuns.assert().isEqualTo(4)
    }

    @Test
    fun `sagaSpecTests resolves all 2-arg and 3-arg call forms unambiguously`() {
        val fixed = mapOf(stockType to "shared")
        var defaultRuns = 0
        var fixedRuns = 0

        val defaultBlock: ProcessorSpec.() -> Unit = {
            whenEvent(placedEvent()) {
                expectCommand(Reserve("apple"), to = stockType.ref("acme", "s-1"))
                defaultRuns++
            }
        }
        val fixedBlock: ProcessorSpec.() -> Unit = {
            whenEvent(placedEvent()) {
                expectCommand(Reserve("apple"), to = stockType.ref("shared", "s-1"))
                fixedRuns++
            }
        }

        val trees = listOf(
            // 2-arg forms
            sagaSpecTests(sagaHandlers) { defaultBlock() },
            sagaSpecTests(sagaHandlers, defaultBlock),
            sagaSpecTests(sagaHandlers, block = defaultBlock),
            // 3-arg forms
            sagaSpecTests(sagaHandlers, fixed) { fixedBlock() },
            sagaSpecTests(sagaHandlers, fixedTenants = fixed) { fixedBlock() },
            sagaSpecTests(sagaHandlers, fixed, fixedBlock),
            sagaSpecTests(sagaHandlers, fixedTenants = fixed, block = fixedBlock),
        )

        var executed = 0
        trees.forEach { stream ->
            val nodes = stream.toList()
            nodes.assert().isNotEmpty()
            nodes.forEach { executed += executeNode(it) }
        }

        executed.assert().isEqualTo(7)
        defaultRuns.assert().isEqualTo(3)
        fixedRuns.assert().isEqualTo(4)
    }

    @Test
    fun `aggregateSpec and aggregateSpecTests resolve positional block and option overloads unambiguously`() {
        var runs = 0
        val block: AggregateSpec<OrderState>.() -> Unit = {
            whenCommand(Place("apple")) {
                expectEvents(Placed("apple"))
                runs++
            }
        }

        aggregateSpec(order) { block() }
        aggregateSpec(order, block)
        aggregateSpec(order, block = block)
        aggregateSpec(order, "order-2") {
            ref.id.assert().isEqualTo("order-2")
            block()
        }
        aggregateSpec(order, id = "order-3", block = block)

        val testStreams = listOf(
            aggregateSpecTests(order) { block() },
            aggregateSpecTests(order, block),
            aggregateSpecTests(order, block = block),
            aggregateSpecTests(order, id = "order-4", block = block),
        )
        var executed = 0
        testStreams.forEach { stream ->
            val nodes = stream.toList()
            nodes.assert().isNotEmpty()
            nodes.forEach { executed += executeNode(it) }
        }

        runs.assert().isEqualTo(9)
        executed.assert().isEqualTo(4)
    }

    @Test
    fun `scheduleSpec and scheduleSpecTests resolve positional block and option overloads unambiguously`() {
        val customStart = Instant.parse("2026-06-01T00:00:00Z")
        var runs = 0
        val block: ScheduleSpec.() -> Unit = {
            enable("hourly", tenantId = "acme")
            advanceTime(1.hours) {
                expectCommand(TickRun(1), to = stockType.ref("acme", "s-1"))
                runs++
            }
        }

        scheduleSpec(scheduleHandlers) { block() }
        scheduleSpec(scheduleHandlers, block)
        scheduleSpec(scheduleHandlers, block = block)
        scheduleSpec(scheduleHandlers, customStart) {
            now.assert().isEqualTo(customStart)
            block()
        }
        scheduleSpec(scheduleHandlers, start = customStart, partitions = 2, block = block)

        val testStreams = listOf(
            scheduleSpecTests(scheduleHandlers) { block() },
            scheduleSpecTests(scheduleHandlers, block),
            scheduleSpecTests(scheduleHandlers, block = block),
            scheduleSpecTests(scheduleHandlers, start = customStart, block = block),
        )
        var executed = 0
        testStreams.forEach { stream ->
            val nodes = stream.toList()
            nodes.assert().isNotEmpty()
            nodes.forEach { executed += executeNode(it) }
        }

        runs.assert().isEqualTo(9)
        executed.assert().isEqualTo(4)
    }

    private fun executeNode(node: DynamicNode): Int = when (node) {
        is DynamicTest -> {
            node.executable.execute()
            1
        }
        is DynamicContainer -> node.children.mapToInt(::executeNode).sum()
        else -> 0
    }
}
