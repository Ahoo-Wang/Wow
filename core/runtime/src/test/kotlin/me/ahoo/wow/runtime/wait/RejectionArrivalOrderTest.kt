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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.subscription.eventually
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * #7288 on one node: a rejection with events is answered as the rejection whichever reaches its wait first, the
 * command's own settlement or the signal of the hop it waits for, which handled the rejection's stream. The order is
 * held on the test's side: by a router that hands the settlement over only once the hop's signal was taken, or by the
 * snapshot's gate, which holds the hop until the answer is in.
 */
class RejectionArrivalOrderTest : WaitCoordinatorFixtures() {
    /** The cancel each test sends; its hop's signal completes [signalled]. */
    private lateinit var cancel: Command<Cancel>

    /** Completed with the first signal of [cancel] that its wait took. */
    private val signalled = CompletableDeferred<CommandResult>()

    /** A coordinator whose settlements reach their waits only once the hop's signal did: the signal first. */
    private val signalFirst = WaitCoordinator(
        executor,
        registry,
        runtime,
        signals,
        origin,
        WaitOptions(),
        router = CommandRouter { _, _, _, local -> local().also { signalled.await() } },
    )

    /** A placed order of [items], and [cancel] of it with [wait], which rejects with an event. */
    private suspend fun placedThenCancel(wait: WaitPlan, items: Int = 0) {
        val placed = place(items = items)
        coordinator.execute(order, placed).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        val id = sequence.incrementAndGet()
        cancel = Command("c-cancel-$id", "r-cancel-$id", placed.ref, Cancel(withEvents = true), wait = wait)
        signalTaken = { if (it.result.commandId == cancel.id) signalled.complete(it.result) }
    }

    /** The rejection the decide function answered, at COMMITTED, from the cancel's decide function. */
    private fun CommandResult.assertRejection() {
        status.assert().isEqualTo(CommandResult.Status.REJECTED)
        error!!.code.assert().isEqualTo("shop.order.locked")
        hop.assert().isEqualTo(Hop.committed("shop"))
        function.assert().isEqualTo(FunctionInfo(FunctionKind.COMMAND, "shop", "order", "Cancel"))
        commandId.assert().isEqualTo(cancel.id)
        version.assert().isEqualTo(2)
        results.assert().isEmpty()
    }

    @Test
    fun `the default wait answers the rejection when the snapshot's signal reaches it before the settlement`(): Unit =
        runBlocking {
            started()
            placedThenCancel(WaitPlan.DEFAULT)
            val answer = withTimeout(5.seconds) { signalFirst.execute(order, cancel) }
            answer.assertRejection()
            // The hop's signal was taken first, and it was the rejection itself.
            signalled.await().copyWith(signalTime = answer.signalTime).assert().isEqualTo(answer)
        }

    @Test
    fun `the default wait answers the rejection when the settlement reaches it before the snapshot's signal`(): Unit =
        runBlocking {
            started()
            placedThenCancel(WaitPlan.DEFAULT)
            snapshotGate = CompletableDeferred()
            val answer = withTimeout(5.seconds) { coordinator.execute(order, cancel) }
            answer.assertRejection()
            // The snapshot handles the rejection's stream once the answer is in: its signal finds no wait.
            snapshotGate!!.complete(Unit)
            withTimeout(5.seconds) { signalled.await() }.copyWith(signalTime = answer.signalTime)
                .assert().isEqualTo(answer)
            registry.size.assert().isEqualTo(0)
        }

    @Test
    fun `an event stream emits the rejection alone, in either order`(): Unit = runBlocking {
        started()
        placedThenCancel(WaitPlan.DEFAULT)
        val first = withTimeout(5.seconds) {
            withContext(StreamedWait {}) { signalFirst.stream(order, cancel).toList() }
        }
        first.single().assertRejection()

        placedThenCancel(WaitPlan.DEFAULT)
        snapshotGate = CompletableDeferred()
        val second = withTimeout(5.seconds) {
            withContext(StreamedWait {}) { coordinator.stream(order, cancel).toList() }
        }
        second.single().assertRejection()
    }

    @Test
    fun `a saga's hop over the rejection's events answers the rejection, though the saga derived from them`(): Unit =
        runBlocking {
            started()
            // The saga reserves stock for the order's item on every entry of the order, the rejection's included.
            placedThenCancel(WaitPlan.of(Hop.handled("order.saga"), Hop.snapshot()).within(5.seconds), items = 1)
            val answer = withTimeout(5.seconds) { signalFirst.execute(order, cancel) }
            answer.assertRejection()
            signalled.await().function.kind.assert().isEqualTo(FunctionKind.COMMAND)
            // The derived reservation still ran: the wait ended at the rejection, not the saga's work.
            val reserved = stock.type.ref("t", "${cancel.ref.id}-1")
            eventually { log.findByRequestId(reserved, "${cancel.requestId}-reserve-1") != null }
        }
}
