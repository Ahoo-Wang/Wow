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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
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
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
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
    private class Wait(hops: List<Hop>, deadlineIn: Long = 10_000, graced: Boolean = true) {
        private val registry = WaitRegistry()

        /** Now, in milliseconds, as the wait's clock reads it: a row moves it. */
        var now = 0L
        private val clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId): Clock = this

            override fun instant(): Instant = Instant.ofEpochMilli(now)
        }

        /** A hold's end as scheduled: its delay, the time it runs at, its task, and the future that runs it. */
        class HoldEnd(val delay: Long, val at: Long, val task: Runnable, val future: FutureTask<Unit>)

        /** Each hold's end as scheduled, in order. */
        val holdEnds = ArrayList<HoldEnd>()
        private val deadlines = WaitDeadlines { delay, task ->
            FutureTask(task, Unit).also { holdEnds += HoldEnd(delay, now + delay, task, it) }
        }
        private val grace = Grace(deadlines, deadlineIn, clock).takeIf { graced }
        private val waiting = checkNotNull(registry.register("w-1", hops, "root", grace = grace))

        /** The ends of holds still scheduled: neither run nor cancelled. */
        val scheduled: Int get() = holdEnds.count { !it.future.isDone }

        val ended: Boolean get() = waiting.ended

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

        /** The node's own settlement as the coordinator hands it over: its results as one ([Waiting.offerAll]). */
        fun settleAsOne(vararg results: CommandResult) {
            waiting.offerAll(results.toList())
            drain()
        }

        /** Signals sent together to this node, as an inherited command's commit and its hop go ([SignalSender.sendAll]). */
        fun signalAll(vararg results: CommandResult) {
            val origin = Origin("shop", "node-1", "127.0.0.1:9090")
            val signals = results.map { WaitSignal(waitId = "w-1", result = it) }
            runBlocking { LocalSignalSender(origin.node, registry).sendAll(origin, signals, Long.MAX_VALUE) }
            drain()
        }

        /** The time of the hold's end that is scheduled comes: it runs. */
        fun grace() {
            val end = holdEnds.single { !it.future.isDone }
            now = end.at
            end.future.run()
            drain()
        }

        /** [end]'s task runs as one that started before it was replaced or cancelled: past its future. */
        fun runLate(end: HoldEnd) {
            end.task.run()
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
            wait.holdEnds.map { it.delay }.assert().containsExactly(HOLD_GRACE_MILLIS)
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
            wait.holdEnds.map { it.delay }.assert().describedAs("a grace for each hold")
                .containsExactly(HOLD_GRACE_MILLIS, HOLD_GRACE_MILLIS)
            wait.signal(result("d-1", committed, results = mapOf("d" to 1)))
            wait.scheduled.assert().isZero()
            wait.emitted.map { it.commandId to it.hop }.assert().containsExactly("root" to saga, "d-1" to snapshot)
            wait.emitted.first().assert().isEqualTo(held)
            wait.emitted.last().results.assert().isEqualTo(mapOf("d" to 1))
        },
        Row("a deadline shorter than the grace: the hold ends at the deadline, answering what main answered") {
            val wait = Wait(listOf(snapshot), deadlineIn = 300)
            wait.settle(result("root", accepted))
            val signalled = result("root", snapshot, snapshotFunction)
            wait.signal(signalled)
            wait.holdEnds.map { it.delay }.assert().containsExactly(300L)
            // The hold's end runs at the deadline, as the deadline's own end does: whichever runs first releases it.
            wait.grace()
            wait.expire()
            wait.emitted.single().assert().isEqualTo(signalled)
            wait.scheduled.assert().isZero()
            val expiredFirst = Wait(listOf(snapshot), deadlineIn = 300)
            expiredFirst.settle(result("root", accepted))
            expiredFirst.signal(signalled)
            val end = expiredFirst.holdEnds.single()
            expiredFirst.expire()
            expiredFirst.runLate(end)
            expiredFirst.emitted.single().assert().isEqualTo(signalled)
            expiredFirst.scheduled.assert().isZero()
        },
        Row("each held command has its own grace: one held later is not released with an earlier one") {
            val wait = Wait(listOf(saga, snapshot))
            wait.settle(result("root", accepted), result("root", committed))
            wait.signal(result("root", saga, sagaFunction, derived = listOf("d-1", "d-2")))
            wait.signal(result("d-1", snapshot, snapshotFunction))
            wait.now = 600
            wait.signal(result("d-2", snapshot, snapshotFunction))
            wait.grace()
            wait.emitted.map { it.commandId }.assert().containsExactly("root", "d-1")
            wait.holdEnds.last().at.assert().describedAs("d-2's own grace").isEqualTo(600 + HOLD_GRACE_MILLIS)
            wait.now = 1_200
            wait.signal(result("d-2", committed, results = put))
            wait.emitted.map { it.commandId }.assert().containsExactly("root", "d-1", "d-2")
            wait.emitted.last().results.assert().isEqualTo(put)
            wait.scheduled.assert().isZero()
        },
        Row("the earliest hold's commit moves the grace's end to the next hold's") {
            val wait = Wait(listOf(saga, snapshot))
            wait.settle(result("root", accepted), result("root", committed))
            wait.signal(result("root", saga, sagaFunction, derived = listOf("d-1", "d-2")))
            wait.signal(result("d-1", snapshot, snapshotFunction))
            wait.now = 600
            wait.signal(result("d-2", snapshot, snapshotFunction))
            wait.now = 800
            wait.signal(result("d-1", committed, results = put))
            wait.holdEnds.map { it.at }.assert().containsExactly(HOLD_GRACE_MILLIS, 600 + HOLD_GRACE_MILLIS)
            wait.scheduled.assert().describedAs("the first cancelled").isEqualTo(1)
            wait.grace()
            wait.emitted.map { it.commandId }.assert().containsExactly("root", "d-1", "d-2")
        },
        Row("a hold's end at the deadline releases every command held, whatever its own grace") {
            val wait = Wait(listOf(saga, snapshot), deadlineIn = 1_300)
            wait.settle(result("root", accepted), result("root", committed))
            wait.signal(result("root", saga, sagaFunction, derived = listOf("d-1", "d-2")))
            wait.now = 400
            wait.signal(result("d-1", snapshot, snapshotFunction))
            wait.now = 600
            wait.signal(result("d-2", snapshot, snapshotFunction))
            wait.holdEnds.single().at.assert().describedAs("the deadline, before d-1's grace").isEqualTo(1_300L)
            wait.grace()
            wait.emitted.map { it.commandId }.assert().containsExactly("root", "d-1", "d-2")
            wait.holdEnds.size.assert().isEqualTo(1)
        },
        Row("holds that end on both sides of the deadline: the earlier at its grace, the later at the deadline") {
            val wait = Wait(listOf(saga, snapshot), deadlineIn = 1_300)
            wait.settle(result("root", accepted), result("root", committed))
            wait.signal(result("root", saga, sagaFunction, derived = listOf("d-1", "d-2")))
            wait.now = 200
            wait.signal(result("d-1", snapshot, snapshotFunction))
            wait.now = 600
            wait.signal(result("d-2", snapshot, snapshotFunction))
            wait.grace()
            wait.now.assert().isEqualTo(200 + HOLD_GRACE_MILLIS)
            wait.emitted.map { it.commandId }.assert().containsExactly("root", "d-1")
            wait.grace()
            wait.now.assert().isEqualTo(1_300L)
            wait.emitted.map { it.commandId }.assert().containsExactly("root", "d-1", "d-2")
        },
        Row("a hop handed over with its commit, by a settlement or one request's signals, schedules no grace") {
            val unchanged = Wait(listOf(snapshot))
            unchanged.settle(result("root", accepted))
            unchanged.settleAsOne(result("root", snapshot), result("root", committed, results = put))
            unchanged.emitted.single().results.assert().isEqualTo(put)
            val duplicate = Wait(listOf(snapshot))
            duplicate.settle(result("root", accepted))
            val twice = result("root", snapshot).copyWith(duplicate = true)
            duplicate.signalAll(twice, result("root", committed).copyWith(duplicate = true))
            duplicate.emitted.single().assert().isEqualTo(twice)
            (unchanged.holdEnds + duplicate.holdEnds).assert().describedAs("no grace scheduled").isEmpty()
        },
        Row("a wait registered without a grace holds until its deadline, then answers what main answered") {
            val wait = Wait(listOf(snapshot), graced = false)
            wait.settle(result("root", accepted))
            val signalled = result("root", snapshot, snapshotFunction)
            wait.signal(signalled)
            wait.emitted.assert().isEmpty()
            wait.expire()
            wait.emitted.single().assert().isEqualTo(signalled)
        },
        Row("a later generation's hop that came early is held from when its generation is reached, not before") {
            val wait = Wait(listOf(saga, snapshot))
            wait.settle(result("root", accepted), result("root", committed))
            wait.signal(result("d-1", snapshot, snapshotFunction))
            wait.holdEnds.assert().describedAs("not held before its generation").isEmpty()
            wait.now = 700
            wait.signal(result("root", saga, sagaFunction, derived = listOf("d-1")))
            wait.holdEnds.single().at.assert().isEqualTo(700 + HOLD_GRACE_MILLIS)
        },
        Row("a commit while other commands go on cancels the grace; a task replaced since does nothing when it runs") {
            val wait = Wait(listOf(saga, snapshot))
            wait.settle(result("root", accepted), result("root", committed))
            wait.signal(result("root", saga, sagaFunction, derived = listOf("d-1", "d-2")))
            wait.signal(result("d-1", snapshot, snapshotFunction))
            val first = wait.holdEnds.single()
            wait.signal(result("d-1", committed, results = put))
            wait.scheduled.assert().describedAs("cancelled by the commit, the wait going on").isZero()
            wait.signal(result("d-2", snapshot, snapshotFunction))
            // The first task was already running when the commit cancelled it, and runs now.
            wait.runLate(first)
            wait.emitted.map { it.commandId }.assert().describedAs("d-2 still held").containsExactly("root", "d-1")
            wait.signal(result("d-2", committed, results = mapOf("d" to 2)))
            wait.emitted.last().results.assert().isEqualTo(mapOf("d" to 2))
            wait.scheduled.assert().describedAs("d-2's task cancelled: none left behind").isZero()
        },
        Row("a task that runs after its waiter left does nothing") {
            val wait = Wait(listOf(snapshot))
            wait.settle(result("root", accepted))
            wait.signal(result("root", snapshot, snapshotFunction))
            val end = wait.holdEnds.single()
            wait.leave()
            wait.runLate(end)
            wait.ended.assert().isFalse()
        },
        Row("#7996 a held SUCCEEDED snapshot proves COMMITTED when FAILED UNKNOWN arrives after it") {
            listOf(listOf(committed, snapshot), listOf(accepted, committed, snapshot)).forEach { plan ->
                val wait = Wait(plan)
                wait.settle(result("root", accepted))
                val snap = result("root", snapshot, snapshotFunction)
                wait.signal(snap)
                val unknown = result("root", committed).failed(FrameworkCodes.COMMAND_UNKNOWN, "reply lost")
                wait.signal(unknown)
                wait.ended.assert().isTrue()
                wait.emitted.map { it.hop }.assert().contains(committed, snapshot)
                wait.emitted.last().assert().isEqualTo(snap)
                wait.scheduled.assert().isZero()
            }
            // UNKNOWN arriving BEFORE snapshot still fails immediately without delay.
            val unknownFirst = Wait(listOf(committed, snapshot))
            unknownFirst.settle(result("root", accepted))
            val unknown = result("root", committed).failed(FrameworkCodes.COMMAND_UNKNOWN, "reply lost")
            unknownFirst.signal(unknown)
            unknownFirst.ended.assert().isTrue()
            unknownFirst.emitted.single().status.assert().isEqualTo(CommandResult.Status.FAILED)
            unknownFirst.signal(result("root", snapshot, snapshotFunction))
            unknownFirst.emitted.size.assert().isEqualTo(1)
        },
        Row(
            "#7996 a held SUCCEEDED snapshot proves COMMITTED when commit is lost: completes or times out at COMMITTED",
        ) {
            listOf(listOf(committed, snapshot), listOf(accepted, committed, snapshot)).forEach { plan ->
                val wait = Wait(plan)
                wait.settle(result("root", accepted))
                val snap = result("root", snapshot, snapshotFunction)
                wait.signal(snap)
                wait.grace()
                wait.ended.assert().isTrue()
                wait.emitted.map { it.hop }.assert().contains(committed, snapshot)
                wait.emitted.last().assert().isEqualTo(snap)
            }
            // When ACCEPTED has not arrived yet either, timeout stage is at least COMMITTED, never earlier.
            val beforeAccepted = Wait(listOf(accepted, committed, snapshot))
            beforeAccepted.signal(result("root", snapshot, snapshotFunction))
            beforeAccepted.expire()
            beforeAccepted.ended.assert().isTrue()
            beforeAccepted.emitted.last().status.assert().isEqualTo(CommandResult.Status.FAILED)
            beforeAccepted.emitted.last().hop.assert().isEqualTo(committed)
        },
        Row(
            "#7996 release() with several derived commands where only some commits arrive completes COMMITTED and HANDLED",
        ) {
            val wait = Wait(listOf(saga, committed, snapshot))
            wait.settle(result("root", accepted), result("root", committed))
            wait.signal(result("root", saga, sagaFunction, derived = listOf("d-1", "d-2")))
            wait.signal(result("d-1", snapshot, snapshotFunction))
            wait.signal(result("d-2", snapshot, snapshotFunction))
            wait.signal(result("d-1", committed, results = put))
            // d-2's commit is lost; its grace releases it and proves its COMMITTED stage.
            wait.grace()
            wait.ended.assert().isTrue()
            wait.emitted.filter { it.hop == committed }.map { it.commandId }.assert()
                .containsExactly("d-1", "d-2")
            val snapshots = wait.emitted.filter { it.hop == snapshot }
            snapshots.map { it.commandId }.assert().containsExactly("d-1", "d-2")
            snapshots.first().results.assert().isEqualTo(put)
            snapshots.last().results.assert().isEmpty()
            wait.scheduled.assert().isZero()
            // A late release on an already-committed or unbuffered id is a no-op; a derived FAILED UNKNOWN also proves
            // COMMITTED without touching root lastReached, and a root release never regresses lastReached past HANDLED.
            val state = WaitState(listOf(committed, snapshot), "root")
            state.release(setOf("missing")).assert().isEmpty()
            val unnamed = result(
                "root",
                Hop.handled("order.view", "shop"),
                FunctionInfo(FunctionKind.PROJECT, "shop", "order", "view"),
            )
            state.offer(unnamed)
            state.offer(result("root", snapshot, snapshotFunction))
            state.release(setOf("missing", "root"))
            state.lastReached!!.hop.assert().isEqualTo(snapshot)
            state.release(setOf("root")).assert().isEmpty()
            val derivedUnknown = Wait(listOf(saga, committed, snapshot))
            derivedUnknown.settle(result("root", accepted), result("root", committed))
            derivedUnknown.signal(result("root", saga, sagaFunction, derived = listOf("d-1")))
            derivedUnknown.signal(result("d-1", snapshot, snapshotFunction))
            derivedUnknown.signal(result("d-1", committed).failed(FrameworkCodes.COMMAND_UNKNOWN, "lost"))
            derivedUnknown.ended.assert().isTrue()
            derivedUnknown.emitted.last().hop.assert().isEqualTo(snapshot)
        },
        Row("a hold that ends unanswered is logged, at its grace and at the deadline") {
            val logger = LoggerFactory.getLogger(Waiting::class.java) as Logger
            val level = logger.level
            logger.level = Level.DEBUG
            LoggedEvents.of<Waiting>().use { logged ->
                val graced = Wait(listOf(snapshot))
                graced.settle(result("root", accepted))
                graced.signal(result("root", snapshot, snapshotFunction))
                graced.grace()
                val expired = Wait(listOf(saga, snapshot))
                expired.settle(result("root", accepted), result("root", committed))
                expired.signal(result("root", saga, sagaFunction, derived = listOf("d-1")))
                expired.signal(result("d-1", snapshot, snapshotFunction))
                expired.expire()
                logged.messages.map { it.substringBefore(";") }.assert().containsExactly(
                    "Wait w-1 held the later hops of commands [root] for their commits, which did not come by its " +
                        "grace: they no longer wait for them, and are answered without the results the commands' decide " +
                        "functions put",
                    "Wait w-1 held the later hops of commands [d-1] for their commits, which did not come by its " +
                        "deadline: they no longer wait for them, and are answered without the results the commands' decide " +
                        "functions put",
                )
            }
            logger.level = level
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

    /** Deadlines that never pass: neither a grace nor the deadline ends the wait, whatever the machine's pace. */
    private val held = WaitDeadlines { _, task -> FutureTask(task, Unit) }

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
                testGroup("shop"),
                slowAppend,
                InMemoryCheckpointStore(),
                InMemoryFailureLedger(),
                listOf(snapshots),
                testOptions(),
                signals = signals,
            )
            val coordinator =
                WaitCoordinator(Executor(Kernel(slowAppend)), registry, runtime, signals, origin, deadlines = held)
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

    /**
     * The coordinator hands a settlement's hops reached at once and its commit to the wait as one: a command that
     * changed nothing, and a duplicate whose subscription is past it, end their wait at that hop without a grace
     * scheduled in between. The deadlines are recorded and never pass.
     */
    @Test
    fun `a settlement of an unchanged command, and of a duplicate with its handled hop, schedules no grace`(): Unit =
        runBlocking {
            val delays = CopyOnWriteArrayList<Long>()
            val recorded = WaitDeadlines { delay, task -> FutureTask(task, Unit).also { delays += delay } }
            val order = aggregate<Order>("shop", "order") {
                initial { Order(it.id) }
                decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.items)) }
                decide<Touch>(Creation.NONE) { _, _ -> Decision.NoOp }
                evolve<Placed> { items = it.items }
            }
            val directory = object : SubscriptionDirectory {
                override fun kindOf(context: String, subscription: String): FunctionKind? =
                    FunctionKind.SYSTEM.takeIf { subscription == SystemSubscriptions.SNAPSHOT }

                override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = true
            }
            val origin = Origin("shop", "node-1", "127.0.0.1:9090")
            val registry = WaitRegistry()
            val coordinator = WaitCoordinator(
                Executor(Kernel(InMemoryEventLog(partitions = 2))),
                registry,
                directory,
                LocalSignalSender(origin.node, registry),
                origin,
                deadlines = recorded,
            )
            val ref = order.type.ref("t", "o-1")
            val placed = Command("c-1", "r-1", ref, Place(3), wait = WaitPlan.of(committed))
            coordinator.execute(order, placed).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val touched = coordinator.execute(order, Command("c-2", "r-2", ref, Touch, wait = WaitPlan.of(snapshot)))
            touched.hop.assert().isEqualTo(snapshot)
            val again = coordinator.execute(order, Command("c-3", "r-1", ref, Place(3), wait = WaitPlan.of(snapshot)))
            again.hop.assert().isEqualTo(snapshot)
            again.duplicate.assert().isTrue()
            delays.assert().describedAs("each wait's deadline only, no grace").hasSize(3)
                .allSatisfy { it.assert().isGreaterThan(HOLD_GRACE_MILLIS) }
        }

    data class Place(val items: Int)
    data class Placed(val items: Int)
    data object Touch

    class Order(val id: String) {
        var items = 0
    }
}
