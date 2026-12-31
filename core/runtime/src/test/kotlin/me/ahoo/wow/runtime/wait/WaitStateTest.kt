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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import org.junit.jupiter.api.Test

class WaitStateTest {
    private val committed = Hop.committed("shop")
    private val saga = Hop.handled("order.saga", "shop")
    private val snapshot = Hop.snapshot("shop")
    private val command = FunctionInfo(FunctionKind.COMMAND, "shop", "order", "Place")
    private val sagaFunction = FunctionInfo(FunctionKind.SAGA, "shop", "order", "saga")
    private val snapshotFunction = FunctionInfo(FunctionKind.SYSTEM, "shop", "snapshot", "snapshot")

    private fun result(
        commandId: String,
        hop: Hop,
        function: FunctionInfo = command,
        derived: List<String> = emptyList(),
        error: ErrorInfo? = null,
    ) = CommandResult(
        commandId = commandId,
        requestId = "r-$commandId",
        correlationId = "root",
        ref = AggregateType("shop", "order").ref("t", commandId),
        hop = hop,
        function = function,
        status = if (error == null) CommandResult.Status.SUCCEEDED else CommandResult.Status.FAILED,
        error = error,
        derived = derived,
        signalTime = 1L,
    )

    @Test
    fun `a single hop completes with its result`() {
        val state = WaitState(listOf(snapshot), "root")
        state.offer(result("root", committed))!!.assert().isEmpty()
        state.lastReached!!.hop.assert().isEqualTo(committed)
        val done = result("root", snapshot, snapshotFunction)
        state.offer(done)!!.assert().containsExactly(done)
        state.outcome.assert().isEqualTo(done)
    }

    @Test
    fun `a duplicate of the root ends the wait at its commit, after a later hop it reached at once`() {
        // #6758: nothing signals a duplicate again, whichever path brought its commit.
        val alone = WaitState(listOf(snapshot), "root")
        val duplicate = result("root", committed).copyWith(duplicate = true)
        alone.offer(duplicate)!!.assert().containsExactly(duplicate)
        alone.outcome.assert().isEqualTo(duplicate)
        // The hop it reached at once comes first, buffered behind the commit, and ends the wait itself.
        val reached = WaitState(listOf(committed, snapshot), "root")
        val atSnapshot = result("root", snapshot, snapshotFunction).copyWith(duplicate = true)
        reached.offer(atSnapshot)!!.assert().isEmpty()
        reached.offer(duplicate)!!.assert().containsExactly(duplicate, atSnapshot)
        reached.outcome.assert().isEqualTo(atSnapshot)
        // A duplicate of a command the chain derived is not the root's: the chain goes on to its snapshot.
        val chain = WaitState(listOf(committed, saga, snapshot), "root")
        chain.offer(result("root", committed))
        chain.offer(result("root", saga, sagaFunction, derived = listOf("d-1")))
        chain.offer(result("d-1", committed).copyWith(duplicate = true))!!.assert().isEmpty()
        chain.outcome.assert().isNull()
    }

    @Test
    fun `a duplicate's commit, a hop of its plan and its end, should be emitted once`() {
        // #6882: the plan's committed hop reached and the wait's end are one result, which the state emits once.
        val state = WaitState(listOf(committed, saga), "root")
        val duplicate = result("root", committed).copyWith(duplicate = true)
        state.offer(duplicate)!!.assert().containsExactly(duplicate)
        state.outcome.assert().isSameAs(duplicate)
        state.offer(duplicate).assert().isNull()
    }

    @Test
    fun `the stage a wait reached never goes back, whatever order its results arrive in`() {
        val state = WaitState(listOf(snapshot), "root")
        val atCommitted = result("root", committed).copyWith(version = 1)
        state.offer(atCommitted)!!.assert().isEmpty()
        // A command topic's ACCEPTED, offered once the broker acknowledged the command, after its commit was signalled.
        state.offer(result("root", Hop.accepted("shop")))!!.assert().isEmpty()
        state.lastReached.assert().isSameAs(atCommitted)
        // In order, the stage moves on.
        val inOrder = WaitState(listOf(snapshot), "root")
        inOrder.offer(result("root", Hop.accepted("shop")))
        inOrder.offer(atCommitted)
        inOrder.lastReached.assert().isSameAs(atCommitted)
    }

    @Test
    fun `a refusal at ACCEPTED is no copy of the ACCEPTED a wait reached, and ends no wait whose command committed`() {
        // #10749: an intake, or an owner that cannot read a body, refuses before the request id is looked up.
        val accepted = result("root", Hop.accepted("shop"))
        val refusal = result("root", Hop.accepted("shop"), error = ErrorInfo("wow.command.invalid", "No."))
            .copyWith(status = CommandResult.Status.REJECTED)
        val refused = WaitState(listOf(committed), "root")
        refused.offer(accepted)
        refused.offer(refusal)!!.assert().containsExactly(refusal)
        refused.outcome.assert().isSameAs(refusal)
        refused.offer(refusal).assert().isNull()
        // A copy of the command's record, read again once it committed: known by its commit, or by a hop held for it.
        for (known in listOf(result("root", committed), result("root", snapshot, snapshotFunction))) {
            val redelivered = WaitState(listOf(snapshot), "root")
            redelivered.offer(accepted)
            redelivered.offer(known)
            redelivered.offer(refusal).assert().isNull()
            redelivered.outcome.assert().isNull()
        }
    }

    @Test
    fun `a result past the hop a wait waits for, of a function its plan does not name, is not its progress`() {
        val state = WaitState(listOf(committed), "root")
        state.offer(
            result(
                "root",
                Hop.handled("order.view", "shop"),
                FunctionInfo(FunctionKind.PROJECT, "shop", "order", "view")
            )
        )
        state.lastReached.assert().isNull()
        val done = result("root", committed)
        state.offer(done)!!.assert().containsExactly(done)
    }

    @Test
    fun `once a hop completed, a derived command's progress does not replace it`() {
        val state = WaitState(listOf(saga, snapshot), "root")
        state.offer(result("root", committed))
        state.offer(result("root", saga, sagaFunction, derived = listOf("e-1")))
        state.lastReached!!.hop.assert().isEqualTo(saga)
        // The derived command commits before its snapshot: the wait still stands at the saga hop it completed.
        state.offer(result("e-1", committed))!!.assert().isEmpty()
        state.lastReached!!.hop.assert().isEqualTo(saga)
    }

    @Test
    fun `a later hop carries the results its command answered at COMMITTED, even when it came first`() {
        val state = WaitState(listOf(snapshot), "root")
        val done = result("root", snapshot, snapshotFunction)
        // The snapshot's signal comes before the commit's own result, as a fast subscription's may: it waits for it
        // (#7896), and ends the wait once the commit came.
        state.offer(done)!!.assert().isEmpty()
        state.offer(result("root", committed).copyWith(results = mapOf("price" to 5)))!!.assert().containsExactly(done)
        state.carry(done).results.assert().isEqualTo(mapOf("price" to 5))
        // Its own results, a result at COMMITTED, and another command's are left as they are.
        val own = done.copyWith(results = mapOf("price" to 6))
        state.carry(own).assert().isSameAs(own)
        val atCommitted = result("root", committed)
        state.carry(atCommitted).assert().isSameAs(atCommitted)
        val other = result("other", snapshot, snapshotFunction)
        state.carry(other).assert().isSameAs(other)
        // A later result at COMMITTED with none, such as a duplicate's, does not replace them.
        state.offer(result("root", committed, snapshotFunction))
        state.carry(done).results.assert().isEqualTo(mapOf("price" to 5))
    }

    @Test
    fun `signals should be deduplicated by hop, command and source context`() {
        val reserved = Hop.committed("inventory")
        val reserve = FunctionInfo(FunctionKind.COMMAND, "inventory", "stock", "Reserve")
        val state = WaitState(listOf(committed, saga, reserved), "root")
        state.offer(result("root", committed))
        state.offer(result("root", saga, sagaFunction, derived = listOf("d-1", "d-2")))!!.assert().hasSize(1)
        val first = result("d-1", reserved, reserve)
        state.offer(first)!!.assert().containsExactly(first)
        // The same signal again, another delivery of it: dropped.
        state.offer(first.copyWith(signalTime = 2L)).assert().isNull()
        SignalKey.of(first.copyWith(signalTime = 2L)).assert().isEqualTo(SignalKey.of(first))
        // The same hop of the same command from another source is not taken for a copy of it.
        val elsewhere = result("d-1", reserved, FunctionInfo(FunctionKind.COMMAND, "shop", "stock", "Reserve"))
        SignalKey.of(elsewhere).assert().isNotEqualTo(SignalKey.of(first))
        state.offer(elsewhere)!!.assert().isEmpty()
        state.outcome.assert().isNull()
        val second = result("d-2", reserved, reserve)
        state.offer(second)!!.assert().containsExactly(second)
        state.outcome.assert().isEqualTo(second)
    }

    @Test
    fun `a saga hop waits for every derived command, whatever order their signals come in`() {
        val state = WaitState(listOf(committed, saga, committed), "root")
        // The derived commands commit before the saga's own signal arrives: they are buffered.
        state.offer(result("d-2", committed))!!.assert().isEmpty()
        state.offer(result("root", committed))!!.map { it.commandId }.assert().containsExactly("root")
        val handled = state.offer(result("root", saga, sagaFunction, derived = listOf("d-1", "d-2")))!!
        // The saga's hop, then the buffered commit of d-2, which now belongs to the generation waited for.
        handled.map { it.commandId }.assert().containsExactly("root", "d-2")
        handled.first().derived.assert().containsExactly("d-1", "d-2")
        state.outcome.assert().isNull()
        val last = state.offer(result("d-1", committed))!!
        last.single().commandId.assert().isEqualTo("d-1")
        state.outcome!!.commandId.assert().isEqualTo("d-1")
    }

    @Test
    fun `each derived command's result is emitted as it settles, the hop completing with the last`() {
        val state = WaitState(listOf(saga, snapshot), "root")
        state.offer(result("root", committed))!!.assert().isEmpty()
        state.offer(result("root", saga, sagaFunction, derived = listOf("d-1", "d-2", "d-3")))!!
            .map { it.commandId }.assert().containsExactly("root")
        state.offer(result("d-2", committed))!!.assert().isEmpty()
        state.offer(result("d-2", snapshot, snapshotFunction))!!.map { it.commandId }.assert().containsExactly("d-2")
        state.offer(result("d-1", committed))!!.assert().isEmpty()
        state.offer(result("d-3", committed))!!.assert().isEmpty()
        state.offer(result("d-1", snapshot, snapshotFunction))!!.map { it.commandId }.assert().containsExactly("d-1")
        state.outcome.assert().isNull()
        // A timeout now reports the saga's hop: the last hop completed.
        state.lastReached!!.hop.assert().isEqualTo(saga)
        val last = result("d-3", snapshot, snapshotFunction)
        state.offer(last)!!.assert().containsExactly(last)
        state.outcome.assert().isEqualTo(last)
    }

    @Test
    fun `a command reaching its hop again through another function is emitted once`() {
        val state = WaitState(listOf(saga, snapshot), "root")
        listOf("root", "d-1", "d-2").forEach { state.offer(result(it, committed)) }
        state.offer(result("root", saga, sagaFunction, derived = listOf("d-1", "d-2")))
        state.offer(result("d-1", snapshot, snapshotFunction))!!.map { it.commandId }.assert().containsExactly("d-1")
        val other = FunctionInfo(FunctionKind.SYSTEM, "shop", "snapshot", "other")
        state.offer(result("d-1", snapshot, other))!!.assert().isEmpty()
        state.outcome.assert().isNull()
        state.offer(result("d-2", snapshot, snapshotFunction))!!.map { it.commandId }.assert().containsExactly("d-2")
        state.outcome!!.commandId.assert().isEqualTo("d-2")
    }

    @Test
    fun `a saga hop of several commands emits each and derives from all of them`() {
        val second = Hop.handled("stock.saga", "shop")
        val state = WaitState(listOf(saga, second, committed), "root")
        listOf("root", "d-1", "d-2").forEach { state.offer(result(it, committed)) }
        state.offer(result("root", saga, sagaFunction, derived = listOf("d-1", "d-2")))
        state.offer(result("d-1", second, sagaFunction, derived = listOf("e-1")))!!
            .map { it.derived }.assert().containsExactly(listOf("e-1"))
        state.offer(result("e-2", committed))!!.assert().isEmpty()
        state.offer(result("d-2", second, sagaFunction, derived = listOf("e-2")))!!
            .map { it.commandId }.assert().containsExactly("d-2", "e-2")
        state.lastReached!!.derived.assert().containsExactly("e-1", "e-2")
        state.offer(result("e-1", committed))!!.map { it.commandId }.assert().containsExactly("e-1")
        state.outcome!!.commandId.assert().isEqualTo("e-1")
    }

    @Test
    fun `a later hop of the same command arriving first is replayed after the earlier one`() {
        val state = WaitState(listOf(committed, snapshot), "root")
        state.offer(result("root", snapshot, snapshotFunction))!!.assert().isEmpty()
        state.offer(result("root", committed))!!.map { it.hop }.assert().containsExactly(committed, snapshot)
        state.outcome!!.hop.assert().isEqualTo(snapshot)
    }

    @Test
    fun `a saga deriving nothing ends the chain early, at its own hop, naming the hops not reached (D212)`() {
        val state = WaitState(listOf(saga, committed, snapshot), "root")
        state.offer(result("root", committed))
        val ended = state.offer(result("root", saga, sagaFunction))!!.single()
        ended.hop.assert().isEqualTo(saga)
        ended.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        ended.chainEnded.assert().isTrue()
        ended.pending.assert().containsExactly(committed, snapshot)
        state.outcome.assert().isEqualTo(ended)
        state.offer(result("d-1", committed)).assert().isNull()
    }

    @Test
    fun `a saga hop of several commands deriving nothing ends the chain with its last command's result`() {
        val second = Hop.handled("payment.saga", "shop")
        val state = WaitState(listOf(saga, committed, second, committed), "root")
        state.offer(result("root", committed))
        state.offer(result("root", saga, sagaFunction, derived = listOf("d-1", "d-2")))
        state.offer(result("d-1", committed))
        state.offer(result("d-2", committed))
        state.offer(result("d-1", second, sagaFunction))!!.single().chainEnded.assert().isFalse()
        val emitted = state.offer(result("d-2", second, sagaFunction))!!
        // The hop's last result is the chain's end itself, not one more result after it.
        emitted.map { it.commandId to it.chainEnded }.assert().containsExactly("d-2" to true)
        emitted.single().pending.assert().containsExactly(committed)
        state.outcome.assert().isEqualTo(emitted.single())
    }

    @Test
    fun `a saga hop deriving nothing that arrived early ends the chain when it is replayed`() {
        val state = WaitState(listOf(committed, saga, snapshot), "root")
        state.offer(result("root", saga, sagaFunction))!!.assert().isEmpty()
        val emitted = state.offer(result("root", committed))!!
        emitted.map { it.hop to it.chainEnded }.assert().containsExactly(committed to false, saga to true)
        emitted.last().pending.assert().containsExactly(snapshot)
        state.outcome.assert().isEqualTo(emitted.last())
    }

    @Test
    fun `a command reaching the hop again does not end the chain before the hop's last command`() {
        val second = Hop.handled("payment.saga", "shop")
        val other = FunctionInfo(FunctionKind.SAGA, "stock", "picker", "saga")
        val state = WaitState(listOf(saga, committed, second, committed), "root")
        state.offer(result("root", committed))
        state.offer(result("root", saga, sagaFunction, derived = listOf("d-1", "d-2")))
        state.offer(result("d-1", committed))
        state.offer(result("d-2", committed))
        state.offer(result("d-1", second, sagaFunction))!!.single().chainEnded.assert().isFalse()
        // The same command at the same hop through another function is taken, emitted once, and ends nothing.
        state.offer(result("d-1", second, other))!!.assert().isEmpty()
        state.outcome.assert().isNull()
        val ended = state.offer(result("d-2", second, sagaFunction))!!.single()
        ended.commandId.assert().isEqualTo("d-2")
        ended.chainEnded.assert().isTrue()
        ended.pending.assert().containsExactly(committed)
    }

    @Test
    fun `a chain that reaches its last hop is not marked as ended early`() {
        val state = WaitState(listOf(saga, committed), "root")
        state.offer(result("root", committed))
        state.offer(result("root", saga, sagaFunction, derived = listOf("d-1")))
        val done = state.offer(result("d-1", committed))!!.single()
        done.chainEnded.assert().isFalse()
        done.pending.assert().isEmpty()
        // A saga as the plan's last hop ends the plan, whatever it derived.
        val last = WaitState(listOf(saga), "root")
        last.offer(result("root", committed))
        last.offer(result("root", saga, sagaFunction))!!.single().chainEnded.assert().isFalse()
    }

    @Test
    fun `a failure of a derived command fails the wait, even when it arrives early`() {
        val state = WaitState(listOf(saga, committed), "root")
        val failed = result("d-1", committed, error = ErrorInfo("stock.out", "none left"))
        state.offer(failed)!!.assert().isEmpty()
        state.offer(result("root", committed))!!.assert().isEmpty()
        state.offer(
            result("root", saga, sagaFunction, derived = listOf("d-1", "d-2"))
        )!!.last().assert().isEqualTo(failed)
        state.outcome.assert().isEqualTo(failed)
        state.offer(result("d-2", committed)).assert().isNull()
    }

    @Test
    fun `a signal is taken once per hop, command and function`() {
        val registry = WaitRegistry()
        val waiting = checkNotNull(registry.register("w-1", listOf(saga, committed), "root"))
        val sagaDone = result("root", saga, sagaFunction, derived = listOf("d-1", "d-2"))
        registry.signal(WaitSignal(waitId = "w-1", result = result("root", committed))).assert().isTrue()
        registry.signal(WaitSignal(waitId = "w-1", result = sagaDone)).assert().isTrue()
        registry.signal(WaitSignal(waitId = "w-1", result = sagaDone)).assert().isFalse()
        registry.signal(WaitSignal(waitId = "w-1", result = result("d-1", committed))).assert().isTrue()
        // The same commit signalled twice does not count for the other derived command.
        registry.signal(WaitSignal(waitId = "w-1", result = result("d-1", committed))).assert().isFalse()
        waiting.ended.assert().isFalse()
        registry.signal(WaitSignal(waitId = "w-1", result = result("d-2", committed))).assert().isTrue()
        waiting.ended.assert().isTrue()
        registry.signal(WaitSignal(waitId = "unknown", result = sagaDone)).assert().isFalse()
        registry.remove("w-1")
        registry.size.assert().isEqualTo(0)
    }

    @Test
    fun `duplicate first signal and repeated root commits are deduplicated before allocating seen sets`() {
        val state = WaitState(listOf(committed, snapshot), "root")
        val first = result("root", committed)
        state.offer(first)!!.assert().containsExactly(first)
        // Duplicate of the very first signal hits the inline firstSeen check and allocates nothing.
        state.offer(first).assert().isNull()
        // Second distinct signal allocates moreSeen; duplicate of it is also dropped.
        val nonTarget = result("root", Hop.accepted("shop"))
        state.offer(nonTarget)!!.assert().isEmpty()
        state.offer(nonTarget).assert().isNull()
        // Final hop completes cleanly.
        val done = result("root", snapshot, snapshotFunction)
        state.offer(done)!!.assert().containsExactly(done)
        state.outcome.assert().isEqualTo(done)
    }

    @Test
    fun `holders returns empty when buffered entries are not held for commit, and tracks held commands cleanly`() {
        val state = WaitState(listOf(committed, snapshot), "root")
        state.holders().assert().isEmpty()
        // Early derived command buffered before its generation is known: not a holder of the current generation.
        state.offer(result("d-1", snapshot, snapshotFunction))!!.assert().isEmpty()
        state.holders().assert().isEmpty()
        // Held HANDLED hop of root before COMMITTED arrives: reported as holder, then cleared once COMMITTED arrives.
        state.offer(result("root", snapshot, snapshotFunction))!!.assert().isEmpty()
        state.holders().assert().containsExactly("root")
        state.offer(result("root", committed))!!.map { it.hop }.assert().containsExactly(committed, snapshot)
        state.holders().assert().isEmpty()
    }
}
