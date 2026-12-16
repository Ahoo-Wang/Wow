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

package me.ahoo.wow.runtime.wait

import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test

/** Covers [WaitRegistry.signalAll] batching paths (0, 1, 2 same/distinct, 3+ mixed) and multi-hop settlements. */
class WaitRegistrySignalAllTest {
    private val ref = AggregateType("shop", "order").ref("t", "o-1")
    private val fn = FunctionInfo(FunctionKind.COMMAND, "shop", "order", "Place")
    private val projFn = FunctionInfo(FunctionKind.PROJECT, "shop", "proj", "onPlaced")

    private fun result(commandId: String, hop: Hop, function: FunctionInfo = fn, duplicate: Boolean = false) =
        CommandResult(
            commandId = commandId,
            requestId = "r-$commandId",
            correlationId = commandId,
            ref = ref,
            hop = hop,
            function = function,
            status = CommandResult.Status.SUCCEEDED,
            version = 1,
            duplicate = duplicate,
            signalTime = 1L,
        )

    @Test
    fun `signalAll handles empty, single, pair same-wait, pair distinct-waits, and multi-signal batches`() {
        val registry = WaitRegistry()
        val committed = Hop.committed("shop")
        val handledA = Hop.handled("proj.a", "shop")

        // 0 signals
        registry.signalAll(emptyList())

        // 1 signal
        val w1 = registry.register("w-1", listOf(committed), "c-1")!!
        registry.signalAll(listOf(WaitSignal(waitId = "w-1", result = result("c-1", committed))))
        w1.ended.assert().isTrue()

        // 2 signals for the SAME wait (duplicate handled hop + commit applied atomically)
        val w2 = registry.register("w-2", listOf(committed, handledA), "c-2")!!
        registry.signalAll(
            listOf(
                WaitSignal(waitId = "w-2", result = result("c-2", handledA, projFn, duplicate = true)),
                WaitSignal(waitId = "w-2", result = result("c-2", committed, duplicate = true)),
            ),
        )
        w2.ended.assert().isTrue()
        val w2Results = buildList {
            while (true) {
                add(w2.results.tryReceive().getOrNull() ?: break)
            }
        }
        w2Results.map { it.hop }.assert().containsExactly(committed, handledA)

        // 2 signals for DIFFERENT waits
        val w3 = registry.register("w-3", listOf(committed), "c-3")!!
        val w4 = registry.register("w-4", listOf(committed), "c-4")!!
        registry.signalAll(
            listOf(
                WaitSignal(waitId = "w-3", result = result("c-3", committed)),
                WaitSignal(waitId = "w-4", result = result("c-4", committed)),
            ),
        )
        w3.ended.assert().isTrue()
        w4.ended.assert().isTrue()

        // 3+ signals: single-wait, 3-signal wait (accepted -> committed -> handled), and unknown waitId mixed together
        val accepted = Hop.accepted("shop")
        val wSingle = registry.register("w-single", listOf(committed), "c-s")!!
        val wMulti = registry.register("w-multi", listOf(accepted, committed, handledA), "c-m")!!
        registry.signalAll(
            listOf(
                WaitSignal(waitId = "w-unknown", result = result("c-x", committed)),
                WaitSignal(waitId = "w-single", result = result("c-s", committed)),
                WaitSignal(waitId = "w-multi", result = result("c-m", accepted)),
                WaitSignal(waitId = "w-multi", result = result("c-m", committed)),
                WaitSignal(waitId = "w-multi", result = result("c-m", handledA, projFn)),
            ),
        )
        wSingle.ended.assert().isTrue()
        wMulti.ended.assert().isTrue()
        val wMultiResults = buildList {
            while (true) {
                add(wMulti.results.tryReceive().getOrNull() ?: break)
            }
        }
        wMultiResults.map { it.hop }.assert().containsExactly(accepted, committed, handledA)
    }

    @Test
    fun `WaitCoordinator settles multi-reached settlement in order`(): Unit = runBlocking {
        data class Touch(val v: Int)
        val model = aggregate<Any>("shop", "order") {
            initial { Any() }
            decide<Touch>(Creation.ALLOWED) { _, _ -> Decision.NoOp }
        }
        val committedHop = Hop.committed("shop")
        val s1Hop = Hop.handled("s1", "shop")
        val router = CommandRouter { _, _, _, _ ->
            Settlement(
                committed = result("c-u", committedHop),
                reached = listOf(
                    result("c-u", s1Hop, projFn).copyWith(derived = listOf("c-child")),
                    result("c-child", committedHop),
                ),
            )
        }
        val directory = object : SubscriptionDirectory {
            override fun kindOf(context: String, name: String): FunctionKind = FunctionKind.SAGA

            override fun hasContext(context: String): Boolean = true

            override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = true
        }
        val coordinator = WaitCoordinator(
            executor = mockk<Executor>(),
            registry = WaitRegistry(),
            directory = directory,
            signals = SignalSender.NONE,
            origin = Origin("shop", "node-1"),
            router = router,
        )
        try {
            val plan = WaitPlan.of(committedHop, s1Hop, committedHop)
            val cmd = Command("c-u", "r-u", model.type.ref("t", "o-1"), Touch(1), wait = plan)
            val outcome = coordinator.execute(model, cmd)
            outcome.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            outcome.hop.assert().isEqualTo(committedHop)
            outcome.commandId.assert().isEqualTo("c-child")
        } finally {
            coordinator.close()
        }
    }
}
