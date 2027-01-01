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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.subscription.SourcedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.WaitHops
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * A rejection with events reaches its wait twice: as its command's result at COMMITTED, from the node that ran it, and
 * as the signal of the subscription the wait waits for, which handled the rejection's stream. Whichever comes first
 * ends the wait, with the same result (#7288). Each signal here is the one [WaitHops] sends, each commit's result the
 * one [toResult] answers, offered in the order a test chooses.
 */
class RejectedStreamHopsTest {
    data class Cancel(val reason: String)

    private val model = aggregate<Any>("shop", "order") {
        initial { Any() }
        decide<Cancel>(Creation.NONE) { _, _ -> Decision.NoOp }
    }
    private val rejection = Rejection("shop.order.locked", "Locked.", mapOf("until" to 7))
    private val origin = Origin("shop", "node-1")
    private val committed = Hop.committed("shop")
    private val saga = Hop.handled("order.saga", "shop")
    private val snapshot = Hop.snapshot("shop")
    private val sent = ArrayList<WaitSignal>()
    private val signals = SignalSender { _, signal, _ -> sent += signal }
    private val clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC)
    private val snapshots = WaitHops(
        Subscription(SystemSubscriptions.SNAPSHOT, SubscriptionFilter("shop"), kind = FunctionKind.SYSTEM) { },
        signals,
        clock,
    )
    private val sagas =
        WaitHops(Subscription.saga("order.saga", SubscriptionFilter("shop")) { HandledEntry.NOTHING }, signals, clock)

    /** The command [id], derived from the root when [derived], and the stream of the rejection's event it committed. */
    private fun rejected(id: String, derived: Boolean = false): Pair<Command<Any>, EventStreamRecord> {
        val causation = Causation("root", "shop.order.o-root@1").takeIf { derived }
        val command: Command<Any> =
            Command(id, "r-$id", model.type.ref("t", "o-$id"), Cancel("late"), causation = causation)
        return command to EventStreamRecord(
            command.ref,
            2,
            command.id,
            command.requestId,
            "shop.order.Cancel",
            NOW,
            listOf(EventRecord("shop.order.CancelAttempted", 1, "{}")),
            Scope.NONE,
            causation = causation,
            headers = EventStreamRecord.rejectionHeaders(rejection),
            appendId = "append-${command.requestId}",
        )
    }

    /** What the node that ran [command] answers for its [stream]'s commit, at its COMMITTED hop. */
    private fun committedResult(command: Command<Any>, stream: EventStreamRecord): CommandResult =
        CommandOutcome.Committed(stream, LogPosition(0, 1), Any(), rejection = stream.rejection)
            .toResult(command, commandFunction(model, command), committed, NOW + 1)

    /** What [hops] signals for [stream], handled with [handled], to a wait whose next hop is [hop]. */
    private fun signal(hops: WaitHops, stream: EventStreamRecord, hop: Hop, handled: HandledEntry): CommandResult {
        sent.clear()
        val wait = WaitContext("w-1", origin, listOf(hop), NOW + 1_000)
        runBlocking { hops.signal(SourcedEntry(LogPosition(0, 1), stream, Transport(wait)), Result.success(handled)) }
        return sent.single().result
    }

    /** The wait's outcome when [first] reaches it before [second], which then changes nothing. */
    private fun outcome(hops: List<Hop>, root: String, first: CommandResult, second: CommandResult): CommandResult {
        val state = WaitState(hops, root)
        state.offer(first)!!.assert().describedAs("what %s ends the wait with", first.hop).containsExactly(first)
        state.offer(second).assert().describedAs("what comes after the end").isNull()
        return state.outcome!!
    }

    /** [result] without the time it was made at, which differs between its two makers. */
    private fun untimed(result: CommandResult) = result.copyWith(signalTime = 0L)

    private fun CommandResult.assertRejection(command: Command<Any>) {
        status.assert().isEqualTo(CommandResult.Status.REJECTED)
        error!!.code.assert().isEqualTo(rejection.code)
        error!!.message.assert().isEqualTo(rejection.message)
        error!!.extensions.assert().isEqualTo(rejection.extensions)
        hop.assert().isEqualTo(committed)
        function.assert().isEqualTo(FunctionInfo(FunctionKind.COMMAND, "shop", "order", "Cancel"))
        commandId.assert().isEqualTo(command.id)
        version.assert().isEqualTo(2)
        results.assert().isEmpty()
        duplicate.assert().isFalse()
    }

    @Test
    fun `the snapshot's signal of a rejection's stream is its command's rejection, the node's own answer`() {
        val (command, stream) = rejected("c-1")
        val atCommit = committedResult(command, stream)
        val signalled = signal(snapshots, stream, snapshot, HandledEntry.NOTHING)
        untimed(signalled).assert().isEqualTo(untimed(atCommit))

        val signalFirst = outcome(listOf(snapshot), command.id, signalled, atCommit)
        val resultFirst = outcome(listOf(snapshot), command.id, atCommit, signalled)
        signalFirst.assertRejection(command)
        untimed(signalFirst).assert().isEqualTo(untimed(resultFirst))
    }

    @Test
    fun `a saga hop over a rejection's events answers the rejection, though the saga derived commands from them`() {
        // Its derived commands run as any; the wait ends at the rejection, which the root's commit would end it with.
        val (command, stream) = rejected("c-1")
        val atCommit = committedResult(command, stream)
        val signalled = signal(sagas, stream, saga, HandledEntry(listOf("d-1")))
        val plan = listOf(saga, snapshot)

        val signalFirst = outcome(plan, command.id, signalled, atCommit)
        signalFirst.assertRejection(command)
        untimed(signalFirst).assert().isEqualTo(untimed(outcome(plan, command.id, atCommit, signalled)))
    }

    @Test
    fun `a later generation's hop over a derived command's rejection answers that rejection in either order`() {
        val (command, stream) = rejected("d-1", derived = true)
        val atCommit = committedResult(command, stream)
        val signalled = signal(snapshots, stream, snapshot, HandledEntry.NOTHING)
        val plan = listOf(saga, snapshot)

        fun outcome(first: CommandResult, second: CommandResult): CommandResult {
            val state = WaitState(plan, "root")
            val root = CommandResult(
                commandId = "root",
                requestId = "r-root",
                correlationId = "root",
                ref = model.type.ref("t", "o-root"),
                hop = saga,
                function = FunctionInfo(FunctionKind.SAGA, "shop", "order", "saga"),
                status = CommandResult.Status.SUCCEEDED,
                derived = listOf(command.id),
                signalTime = NOW,
            )
            val place = FunctionInfo(FunctionKind.COMMAND, "shop", "order", "Place")
            state.offer(root.copyWith(hop = Hop.committed("shop"), function = place))!!.assert().isEmpty()
            state.offer(root)!!.assert().containsExactly(root)
            state.offer(first)!!.assert().containsExactly(first)
            state.offer(second).assert().isNull()
            return state.outcome!!
        }

        val signalFirst = outcome(signalled, atCommit)
        signalFirst.assertRejection(command)
        signalFirst.correlationId.assert().isEqualTo("root")
        untimed(signalFirst).assert().isEqualTo(untimed(outcome(atCommit, signalled)))
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}
