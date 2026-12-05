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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.FutureTask
import kotlin.time.Duration.Companion.seconds

/**
 * The rule of the waits' answers (#7895, #7896): a wait answers from everything it was handed, whatever order it
 * arrives in. A later hop of a command carries the results its decide function put, though the subscription's signal
 * came before the command's commit reached the wait; a timeout answers at the furthest stage the root command reached.
 *
 * The rows drive a registered wait as its waiter does: each result is carried the moment it is published, as the
 * coordinator's emit loop takes it ([emitted]), so an answer published before the commit came shows without it.
 */
class WaitHandedResultsTest {
    private val accepted = Hop.accepted("shop")
    private val committed = Hop.committed("shop")
    private val saga = Hop.handled("order.saga", "shop")
    private val snapshot = Hop.snapshot("shop")
    private val command = FunctionInfo(FunctionKind.COMMAND, "shop", "order", "Place")
    private val sagaFunction = FunctionInfo(FunctionKind.SAGA, "shop", "order", "saga")
    private val snapshotFunction = FunctionInfo(FunctionKind.SYSTEM, "shop", "snapshot", "snapshot")
    private val put = mapOf("items" to 3)

    private fun result(
        commandId: String,
        hop: Hop,
        function: FunctionInfo = command,
        results: Map<String, Any> = emptyMap(),
        derived: List<String> = emptyList(),
    ) = CommandResult(
        commandId = commandId,
        requestId = "r-$commandId",
        correlationId = "root",
        ref = AggregateType("shop", "order").ref("t", commandId),
        hop = hop,
        function = function,
        status = CommandResult.Status.SUCCEEDED,
        results = results,
        derived = derived,
        signalTime = 1L,
    )

    /**
     * A wait of [hops] for the command `root`, its deadline [deadlineIn] ms from now, its results taken as its waiter
     * takes them. The ends of its holds are scheduled on [holdEnds], which a row runs itself ([grace]).
     */
    private class Wait(hops: List<Hop>, deadlineIn: Long = 10_000) {
        private val registry = WaitRegistry()

        /** Each hold's end as scheduled: its delay and its task. */
        val holdEnds = ArrayList<Pair<Long, FutureTask<Unit>>>()
        private val deadlines = WaitDeadlines { delay, task -> FutureTask(task, Unit).also { holdEnds += delay to it } }
        private val clock = Clock.fixed(Instant.ofEpochMilli(0), ZoneOffset.UTC)
        private val waiting =
            checkNotNull(registry.register("w-1", hops, "root", grace = Grace(deadlines, deadlineIn, clock)))

        /** The ends of holds still scheduled: neither run nor cancelled. */
        val scheduled: Int get() = holdEnds.count { !it.second.isDone }

        /** What the waiter emitted, each result carried when it took it. */
        val emitted = ArrayList<CommandResult>()

        fun signal(result: CommandResult) {
            registry.signal(WaitSignal(waitId = "w-1", result = result))
            drain()
        }

        /** The node's own settlement, which offers its results itself. */
        fun settle(vararg results: CommandResult) {
            results.forEach { waiting.offer(it) }
            drain()
        }

        /** The grace of the hold passes: its scheduled end runs. */
        fun grace() {
            holdEnds.single { !it.second.isDone }.second.run()
            drain()
        }

        /** The waiter leaves, as its stream ends or its caller cancels. */
        fun leave() {
            registry.remove("w-1")
        }

        fun expire() {
            waiting.expire(2L) { hop ->
                if (hop.stage >= Stage.COMMITTED) "after reaching $hop" else "at $hop, before the outcome was known"
            }
            drain()
        }

        private fun drain() {
            while (true) {
                val next = waiting.results.tryReceive().getOrNull() ?: return
                emitted += waiting.carry(next)
            }
        }
    }

    private class Row(val name: String, val run: () -> Unit)

    private val rows = listOf(
        Row("#7896 a root's snapshot signalled before its commit ends the wait with the results its decide put") {
            val wait = Wait(listOf(snapshot))
            wait.settle(result("root", accepted))
            wait.signal(result("root", snapshot, snapshotFunction))
            wait.settle(result("root", committed, results = put))
            wait.emitted.map { it.hop }.assert().containsExactly(snapshot)
            wait.emitted.last().results.assert().isEqualTo(put)
        },
        Row("#7896 an accepted-first plan: the snapshot before the commit carries its results") {
            val wait = Wait(listOf(accepted, snapshot))
            wait.settle(result("root", accepted))
            wait.signal(result("root", snapshot, snapshotFunction))
            wait.settle(result("root", committed, results = put))
            wait.emitted.map { it.hop }.assert().containsExactly(accepted, snapshot)
            wait.emitted.last().results.assert().isEqualTo(put)
        },
        Row("#7896 a command topic's root: the owner's snapshot signal beats its commit signal") {
            val wait = Wait(listOf(snapshot))
            wait.settle(result("root", accepted))
            wait.signal(result("root", snapshot, snapshotFunction))
            wait.signal(result("root", committed, results = put))
            wait.emitted.single().results.assert().isEqualTo(put)
        },
        Row("#7896 a derived command's snapshot signalled before its commit carries the results it put") {
            val wait = Wait(listOf(saga, snapshot))
            wait.settle(result("root", accepted), result("root", committed))
            wait.signal(result("root", saga, sagaFunction, derived = listOf("d-1")))
            wait.signal(result("d-1", snapshot, snapshotFunction))
            wait.signal(result("d-1", committed, results = put))
            wait.emitted.map { it.commandId to it.hop }.assert().containsExactly("root" to saga, "d-1" to snapshot)
            wait.emitted.last().results.assert().isEqualTo(put)
        },
        Row("#7896 a command that changed nothing: its hop reached at once is offered before its commit") {
            val wait = Wait(listOf(snapshot))
            wait.settle(result("root", accepted))
            // As the node's settlement offers them: the later hops it reached at once, then its commit, the waiter's
            // thread taking what was published in between.
            wait.settle(result("root", snapshot, snapshotFunction))
            wait.settle(result("root", committed, results = put))
            wait.emitted.single().results.assert().isEqualTo(put)
        },
        Row("a commit within the grace: the held hop carries its results, and the grace's end is cancelled") {
            val wait = Wait(listOf(snapshot))
            wait.settle(result("root", accepted))
            wait.signal(result("root", snapshot, snapshotFunction))
            wait.holdEnds.map { it.first }.assert().containsExactly(HOLD_GRACE_MILLIS)
            wait.settle(result("root", committed, results = put))
            wait.emitted.single().results.assert().isEqualTo(put)
            wait.scheduled.assert().isZero()
        },
        Row("no commit within the grace: released at the grace, not the deadline, answering what main answered") {
            val wait = Wait(listOf(snapshot))
            wait.settle(result("root", accepted))
            val signalled = result("root", snapshot, snapshotFunction, results = mapOf("own" to 1))
            wait.signal(signalled)
            wait.emitted.assert().describedAs("held for the commit").isEmpty()
            wait.grace()
            // The signalled result itself, as main answered it at once: its stage, status and the results it carried.
            wait.emitted.single().assert().isEqualTo(signalled)
        },
        Row("a commit after the release changes nothing, as a signal after an answer does") {
            val wait = Wait(listOf(snapshot))
            wait.settle(result("root", accepted))
            val signalled = result("root", snapshot, snapshotFunction)
            wait.signal(signalled)
            wait.grace()
            wait.signal(result("root", committed, results = put))
            wait.emitted.single().assert().isEqualTo(signalled)
        },
        Row("a release that leaves the wait going: the commit after it changes nothing, the next hold has its grace") {
            val wait = Wait(listOf(saga, snapshot))
            wait.settle(result("root", accepted))
            val held = result("root", saga, sagaFunction, derived = listOf("d-1"))
            wait.signal(held)
            wait.grace()
            wait.signal(result("root", committed, results = put))
            wait.signal(result("d-1", snapshot, snapshotFunction))
            wait.holdEnds.size.assert().describedAs("a grace for each hold").isEqualTo(2)
            wait.signal(result("d-1", committed, results = mapOf("d" to 1)))
            wait.emitted.map { it.commandId to it.hop }.assert().containsExactly("root" to saga, "d-1" to snapshot)
            wait.emitted.first().assert().isEqualTo(held)
            wait.emitted.last().results.assert().isEqualTo(mapOf("d" to 1))
        },
        Row("a deadline shorter than the grace: the hold ends at the deadline, answering what main answered") {
            val wait = Wait(listOf(snapshot), deadlineIn = 300)
            wait.settle(result("root", accepted))
            val signalled = result("root", snapshot, snapshotFunction)
            wait.signal(signalled)
            wait.holdEnds.map { it.first }.assert().containsExactly(300L)
            wait.expire()
            wait.emitted.single().assert().isEqualTo(signalled)
            wait.scheduled.assert().isZero()
        },
        Row("no hold's end outlives its wait: one per wait, cancelled at a failure, the deadline, or a leave") {
            fun held(vararg derived: String) = Wait(listOf(saga, snapshot)).apply {
                settle(result("root", accepted), result("root", committed))
                signal(result("root", saga, sagaFunction, derived = derived.toList()))
                derived.forEach { signal(result(it, snapshot, snapshotFunction)) }
            }
            val failed = held("d-1", "d-2")
            failed.holdEnds.size.assert().describedAs("one for the wait's holds").isEqualTo(1)
            failed.signal(result("d-2", committed).failed("shop.order.locked", "locked"))
            failed.scheduled.assert().describedAs("after a failure").isZero()
            val expired = held("d-1")
            expired.expire()
            expired.scheduled.assert().describedAs("after the deadline").isZero()
            val left = held("d-1")
            left.leave()
            left.scheduled.assert().describedAs("after the waiter left").isZero()
        },
        Row("a plan that names no later hop answers at its commit, though a later hop's signal came first") {
            val wait = Wait(listOf(committed))
            wait.settle(result("root", accepted))
            wait.signal(result("root", snapshot, snapshotFunction))
            val done = result("root", committed, results = put)
            wait.settle(done)
            wait.emitted.assert().containsExactly(done)
        },
        Row("a later hop the plan does not name is progress at once, not held for the commit") {
            val projection = FunctionInfo(FunctionKind.PROJECT, "shop", "order", "view")
            val view = result("root", Hop.handled("order.view", "shop"), projection)
            val state = WaitState(listOf(snapshot), "root")
            state.offer(result("root", accepted))
            state.offer(view)!!.assert().isEmpty()
            state.lastReached.assert().isEqualTo(view)
        },
        Row("a failure at a hop the plan names ends the wait at once, before the commit") {
            val wait = Wait(listOf(snapshot))
            wait.settle(result("root", accepted))
            val parked = result("root", snapshot, snapshotFunction).failed("wow.subscription.parked", "parked")
            wait.signal(parked)
            wait.emitted.single().assert().isEqualTo(parked)
        },
        Row("a deadline that passes after the wait ended answers nothing more") {
            val wait = Wait(listOf(snapshot))
            wait.settle(result("root", accepted), result("root", committed, results = put))
            wait.signal(result("root", snapshot, snapshotFunction))
            wait.expire()
            wait.emitted.single().results.assert().isEqualTo(put)
        },
        Row("#7895 a timeout of an accepted-first plan answers at the commit its wait was handed") {
            val wait = Wait(listOf(accepted, snapshot))
            wait.settle(result("root", accepted))
            wait.settle(result("root", committed, results = put))
            wait.expire()
            val final = wait.emitted.last()
            final.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
            final.hop.assert().isEqualTo(committed)
            final.error!!.message.assert().isEqualTo("after reaching $committed")
            final.results.assert().isEqualTo(put)
        },
        Row("#7895 a timeout of an accepted-first plan whose commit was signalled answers at the commit") {
            val wait = Wait(listOf(accepted, Hop.handled("order.view", "shop")))
            wait.settle(result("root", accepted))
            wait.signal(result("root", committed))
            wait.expire()
            wait.emitted.last().hop.assert().isEqualTo(committed)
        },
        Row("once a saga hop completed, a derived command's commit does not replace it") {
            val wait = Wait(listOf(saga, snapshot))
            wait.settle(result("root", accepted), result("root", committed))
            wait.signal(result("root", saga, sagaFunction, derived = listOf("d-1")))
            wait.signal(result("d-1", committed))
            wait.expire()
            wait.emitted.last().hop.assert().isEqualTo(saga)
        },
        Row("#7895 a command topic's owner signals the commit before the broker's acknowledgement arrives") {
            val wait = Wait(listOf(accepted, snapshot))
            wait.signal(result("root", committed, results = put))
            wait.settle(result("root", accepted))
            wait.expire()
            val final = wait.emitted.last()
            final.hop.assert().isEqualTo(committed)
            final.error!!.message.assert().isEqualTo("after reaching $committed")
        },
        Row("a failure of a command whose later hop was held answers after that hop, which proves its commit") {
            val wait = Wait(listOf(snapshot))
            wait.settle(result("root", accepted))
            wait.signal(result("root", snapshot, snapshotFunction))
            // The owner's reply lost: the node answers the commit as unknown, though the snapshot handled it.
            wait.settle(result("root", committed).failed(FrameworkCodes.COMMAND_UNKNOWN, "unknown"))
            val final = wait.emitted.single()
            final.hop.assert().isEqualTo(snapshot)
            final.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        },
        Row("a derived command's later hop, after a saga hop completed, is not the root's progress") {
            val view = Hop.handled("order.view", "shop")
            val wait = Wait(listOf(saga, view, snapshot))
            wait.settle(result("root", accepted), result("root", committed))
            wait.signal(result("root", saga, sagaFunction, derived = listOf("d-1")))
            wait.signal(result("d-1", committed))
            wait.signal(result("d-1", snapshot, snapshotFunction))
            wait.expire()
            wait.emitted.last().hop.assert().isEqualTo(saga)
        },
        Row("#7895 the stage reached never goes back: a late ACCEPTED after the commit of an accepted-first plan") {
            val wait = Wait(listOf(accepted, snapshot))
            wait.settle(result("root", accepted))
            wait.signal(result("root", committed))
            wait.signal(result("root", accepted, FunctionInfo(FunctionKind.COMMAND, "shop", "order", "Other")))
            wait.expire()
            wait.emitted.last().hop.assert().isEqualTo(committed)
        },
    )

    @TestFactory
    fun `a wait answers from everything it was handed, whatever order it arrives in`(): List<DynamicTest> =
        rows.map { DynamicTest.dynamicTest(it.name, it.run) }

    /**
     * #7896 end to end: the owning node's log hands its commit to the snapshot subscription inside the append, so the
     * snapshot's signal reaches the wait while the settlement is still in the kernel. The append stays there until
     * [release]. Once the signal was applied, a probe asks whether the wait still takes signals: a wait that ended at
     * that signal released the append only once its collector had that result (what the old order emitted, without
     * the results); a wait that holds the signal for the commit releases it at once. No sleep decides either order.
     */
    @Test
    fun `a streamed wait whose snapshot signal beats the settlement ends with the results the decide put`(): Unit =
        runBlocking {
            val release = CompletableDeferred<Unit>()
            val endedAtSignal = CompletableDeferred<Boolean>()
            val log = InMemoryEventLog(partitions = 2)
            val slowAppend: EventLog = object : EventLog by log {
                override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                    log.append(stream, transport).also { release.await() }

                override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
                    log.appendAll(streams).also { release.await() }
            }
            val order = aggregate<Order>("shop", "order") {
                initial { Order(it.id) }
                decide<Place>(Creation.ALLOWED) { _, body ->
                    putResult("items", body.items)
                    Decision.events(Placed(body.items))
                }
                evolve<Placed> { items = it.items }
            }
            val registry = WaitRegistry()
            val origin = Origin("shop", "node-1", "127.0.0.1:9090")
            val local = LocalSignalSender(origin.node, registry)
            val probe = FunctionInfo(FunctionKind.COMMAND, "shop", "order", "Probe")
            val signals = object : SignalSender {
                override suspend fun send(origin: Origin, signal: WaitSignal, deadline: Long) {
                    local.send(origin, signal, deadline)
                    if (signal.result.hop == snapshot) {
                        // A late ACCEPTED from another source changes nothing; it is taken only by a wait still going.
                        val probed = WaitSignal(
                            waitId = signal.waitId,
                            result = signal.result.copyWith(hop = accepted, function = probe),
                        )
                        val going = registry.signal(probed)
                        endedAtSignal.complete(!going)
                        if (going) release.complete(Unit)
                    }
                }
            }
            val snapshots = Subscription("wow.snapshot", SubscriptionFilter("shop"), kind = FunctionKind.SYSTEM) { }
            val runtime = SubscriptionRuntime(
                "shop",
                slowAppend,
                InMemoryCheckpointStore(),
                InMemoryFailureLedger(),
                listOf(snapshots),
                testOptions(),
                signals = signals,
            )
            val coordinator =
                WaitCoordinator(Executor(Kernel(slowAppend)), registry, runtime, signals, origin, WaitOptions())
            runtime.start(setOf(0, 1))
            try {
                val seen = ArrayList<CommandResult>()
                val placed = Command("c-1", "r-1", order.type.ref("t", "o-1"), Place(3), wait = WaitPlan.DEFAULT)
                withTimeout(30.seconds) {
                    withContext(StreamedWait { }) {
                        coordinator.stream(order, placed).collect {
                            seen += it
                            release.complete(Unit)
                        }
                    }
                }
                endedAtSignal.await().assert().describedAs("the wait ended at the snapshot's signal").isFalse()
                seen.map { it.hop }.assert().containsExactly(snapshot)
                seen.single().results.assert().describedAs("the results the decide function put").isEqualTo(put)
            } finally {
                release.complete(Unit)
                runtime.stop()
            }
        }

    data class Place(val items: Int)
    data class Placed(val items: Int)

    class Order(val id: String) {
        var items = 0
    }
}
