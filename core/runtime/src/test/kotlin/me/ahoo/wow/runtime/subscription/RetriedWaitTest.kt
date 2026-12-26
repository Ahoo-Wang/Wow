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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.WaitState
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * Whoever handles a commit answers its wait, and a copy the tail delivers later answers nothing (#10766):
 * a retry that handles a commit before the tail delivers it signals the wait with what the handler derived or rejected,
 * and the skipped copy never sends an empty success that would falsely mark a saga chain ended.
 */
class RetriedWaitTest {
    private val log = InMemoryEventLog(partitions = 1)
    private val appender = Appender(log)
    private val checkpoints = InMemoryCheckpointStore()
    private val ledger = InMemoryFailureLedger()
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()
    private val sent = CopyOnWriteArrayList<WaitSignal>()
    private val origin = Origin("shop", "node-1")

    @AfterEach
    fun stop(): Unit = runBlocking {
        started.forEach { it.stop() }
    }

    private fun gatedLog(holdAtVersion: Int, gate: CompletableDeferred<Unit>, reached: CompletableDeferred<Unit>): EventLog =
        object : EventLog by log {
            override fun tail(partition: Int, after: Long?): Flow<LogEntry> = log.tail(partition, after).transform {
                if (it.stream.ref == cart("x") && it.stream.version == holdAtVersion) {
                    reached.complete(Unit)
                    gate.await()
                }
                emit(it)
            }
        }

    private fun waitTransport(waitId: String, vararg hops: Hop): Transport =
        Transport(WaitContext(waitId, origin, hops.toList(), Long.MAX_VALUE))

    private suspend fun startRuntime(
        eventLog: EventLog,
        subscription: Subscription,
        signals: SignalSender = SignalSender { _, signal, _ -> sent += signal },
        failureLedger: FailureLedger = ledger,
    ): SubscriptionRuntime = SubscriptionRuntime(
        testGroup("group"),
        eventLog,
        checkpoints,
        failureLedger,
        listOf(subscription),
        testOptions(maxAttempts = 1, checkpointInterval = 1.hours, stopTimeout = 200.milliseconds),
        signals = signals,
    ).also {
        started += it
        it.start(setOf(0))
    }

    private fun committedRoot(commandId: String): CommandResult = CommandResult(
        commandId = commandId,
        requestId = "r-$commandId",
        correlationId = commandId,
        ref = cart("x"),
        hop = Hop.committed("shop"),
        function = FunctionInfo(FunctionKind.COMMAND, "shop", "cart", "Act"),
        status = CommandResult.Status.SUCCEEDED,
        version = 2,
        duplicate = false,
        signalTime = 0L,
    )

    private fun committedDerived(commandId: String): CommandResult = CommandResult(
        commandId = commandId,
        requestId = "r-$commandId",
        correlationId = "c-2",
        ref = AggregateType("other", "target").ref("t", "t-1"),
        hop = Hop.committed("other"),
        function = FunctionInfo(FunctionKind.COMMAND, "other", "target", "Act"),
        status = CommandResult.Status.SUCCEEDED,
        version = 1,
        duplicate = false,
        signalTime = 0L,
    )

    @Test
    fun `retry handling commit before tail signals derived commands and skipped copy does not end chain`(): Unit =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val reached = CompletableDeferred<Unit>()
            val failing = AtomicBoolean(true)
            val handled = Handled()
            val saga = Subscription.saga(SAGA, SubscriptionFilter("shop")) { entry ->
                if (entry.version == 1 && failing.get()) error("x1 fails")
                handled.record(entry)
                if (entry.version == 2) HandledEntry(listOf("derived-1")) else HandledEntry.NOTHING
            }
            val runtime = startRuntime(gatedLog(holdAtVersion = 2, gate, reached), saga)

            appender.append("x")
            eventually { ledger.parked(SAGA_ID, cart("x")) != null }

            val plan = listOf(Hop.handled(SAGA, "shop"), Hop.committed("other"))
            appender.append("x", transport = waitTransport("w-x2", *plan.toTypedArray()))
            reached.await()

            failing.set(false)
            runtime.retry(SAGA, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)

            // The retry already signalled x2 with derived-1 before the tail is released.
            eventually { sent.any { it.waitId == "w-x2" } }
            sent.filter { it.waitId == "w-x2" }.map { it.result.status to it.result.derived }
                .assert().containsExactly(CommandResult.Status.SUCCEEDED to listOf("derived-1"))

            // Releasing the tail delivers x2 (skipped copy) and x3 (fence): x2 emits no second empty signal.
            gate.complete(Unit)
            appender.append("x", transport = waitTransport("w-x3", Hop.handled(SAGA, "shop")))
            eventually { sent.any { it.waitId == "w-x3" } }

            val x2Signals = sent.filter { it.waitId == "w-x2" }
            x2Signals.assert().hasSize(1)
            val state = WaitState(plan, "c-2")
            state.offer(committedRoot("c-2"))
            x2Signals.forEach { state.offer(it.result) }
            state.outcome.assert().isNull()
            state.offer(committedDerived("derived-1"))
            val outcome = state.outcome!!
            outcome.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            outcome.chainEnded.assert().isFalse()
            outcome.pending.assert().isEmpty()
            handled.versionsOf("x").assert().containsExactly(1, 2, 3)
        }

    @Test
    fun `retry handling a saga rejection signals REJECTED with its code and skipped copy stays silent`(): Unit =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val reached = CompletableDeferred<Unit>()
            val failing = AtomicBoolean(true)
            val saga = Subscription.saga(SAGA, SubscriptionFilter("shop")) { entry ->
                if (entry.version == 1 && failing.get()) error("x1 fails")
                if (entry.version == 2) {
                    HandledEntry(rejection = ErrorInfo("other.declined", "Declined."))
                } else {
                    HandledEntry.NOTHING
                }
            }
            val runtime = startRuntime(gatedLog(holdAtVersion = 2, gate, reached), saga)

            appender.append("x")
            eventually { ledger.parked(SAGA_ID, cart("x")) != null }

            val plan = listOf(Hop.handled(SAGA, "shop"), Hop.committed("other"))
            appender.append("x", transport = waitTransport("w-x2", *plan.toTypedArray()))
            reached.await()

            failing.set(false)
            runtime.retry(SAGA, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
            gate.complete(Unit)
            appender.append("x", transport = waitTransport("w-x3", Hop.handled(SAGA, "shop")))
            eventually { sent.any { it.waitId == "w-x3" } }

            val x2Signals = sent.filter { it.waitId == "w-x2" }
            x2Signals.assert().hasSize(1)
            val result = x2Signals.single().result
            result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            result.error!!.code.assert().isEqualTo("other.declined")
            val state = WaitState(plan, "c-2")
            state.offer(result)
            state.outcome!!.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            state.outcome!!.error!!.code.assert().isEqualTo("other.declined")
        }

    @Test
    fun `retry throwing a HandlingRejectedException signals REJECTED after reparking the ledger`(): Unit =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val reached = CompletableDeferred<Unit>()
            val failing = AtomicBoolean(true)
            val parkedFromAtSignal = AtomicReference<Int?>()
            val signals = SignalSender { _, signal, _ ->
                if (signal.waitId == "w-x2") {
                    parkedFromAtSignal.set(ledger.parked(SAGA_ID, cart("x"))?.fromVersion)
                }
                sent += signal
            }
            val saga = Subscription.saga(SAGA, SubscriptionFilter("shop")) { entry ->
                if (entry.version == 1 && failing.get()) error("x1 fails")
                if (entry.version == 2) {
                    throw HandlingRejectedException(ErrorInfo("other.refused", "Refused."), "refused")
                }
                HandledEntry.NOTHING
            }
            val runtime = startRuntime(gatedLog(holdAtVersion = 2, gate, reached), saga, signals)

            appender.append("x")
            eventually { ledger.parked(SAGA_ID, cart("x")) != null }

            val plan = listOf(Hop.handled(SAGA, "shop"), Hop.committed("other"))
            appender.append("x", transport = waitTransport("w-x2", *plan.toTypedArray()))
            reached.await()

            failing.set(false)
            runtime.retry(SAGA, cart("x")).assert().isEqualTo(RetryOutcome.PARKED)
            eventually { sent.any { it.waitId == "w-x2" } }

            parkedFromAtSignal.get().assert().isEqualTo(2)
            val result = sent.single { it.waitId == "w-x2" }.result
            result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            result.error!!.code.assert().isEqualTo("other.refused")
            val state = WaitState(plan, "c-2")
            state.offer(result)
            state.outcome!!.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            gate.complete(Unit)
        }

    @Test
    fun `retry failing technically at x2 signals FAILED after reparking the ledger`(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val reached = CompletableDeferred<Unit>()
        val failing = AtomicBoolean(true)
        val parkedFromAtSignal = AtomicReference<Int?>()
        val signals = SignalSender { _, signal, _ ->
            if (signal.waitId == "w-x2") {
                parkedFromAtSignal.set(ledger.parked(SAGA_ID, cart("x"))?.fromVersion)
            }
            sent += signal
        }
        val saga = Subscription.saga(SAGA, SubscriptionFilter("shop")) { entry ->
            if (entry.version == 1 && failing.get()) error("x1 fails")
            if (entry.version == 2) error("x2 fails")
            HandledEntry.NOTHING
        }
        val runtime = startRuntime(gatedLog(holdAtVersion = 2, gate, reached), saga, signals)

        appender.append("x")
        eventually { ledger.parked(SAGA_ID, cart("x")) != null }

        val plan = listOf(Hop.handled(SAGA, "shop"), Hop.committed("other"))
        appender.append("x", transport = waitTransport("w-x2", *plan.toTypedArray()))
        reached.await()

        failing.set(false)
        runtime.retry(SAGA, cart("x")).assert().isEqualTo(RetryOutcome.PARKED)
        eventually { sent.any { it.waitId == "w-x2" } }

        parkedFromAtSignal.get().assert().isEqualTo(2)
        val result = sent.single { it.waitId == "w-x2" }.result
        result.status.assert().isEqualTo(CommandResult.Status.FAILED)
        result.error!!.code.assert().isEqualTo(ResultCodes.SUBSCRIPTION_PARKED)
        gate.complete(Unit)
    }

    @Test
    fun `retry handling x2 and stopping at x3 sends only derived signal when x2 copy goes through lane`(): Unit =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val reached = CompletableDeferred<Unit>()
            val failV1 = AtomicBoolean(true)
            val failV3 = AtomicBoolean(true)
            val saga = Subscription.saga(SAGA, SubscriptionFilter("shop")) { entry ->
                if (entry.version == 1 && failV1.get()) error("x1 fails")
                if (entry.version == 3 && failV3.get()) error("x3 fails")
                if (entry.version == 2) HandledEntry(listOf("derived-1")) else HandledEntry.NOTHING
            }
            val runtime = startRuntime(gatedLog(holdAtVersion = 2, gate, reached), saga)

            appender.append("x")
            eventually { ledger.parked(SAGA_ID, cart("x")) != null }

            val plan = listOf(Hop.handled(SAGA, "shop"), Hop.committed("other"))
            appender.append("x", transport = waitTransport("w-x2", *plan.toTypedArray()))
            appender.append("x", transport = waitTransport("w-x3", Hop.handled(SAGA, "shop")))
            reached.await()

            failV1.set(false)
            runtime.retry(SAGA, cart("x")).assert().isEqualTo(RetryOutcome.PARKED)
            eventually { ledger.parked(SAGA_ID, cart("x"))?.fromVersion == 3 }

            // Release the tail: x2 is below parked fromVersion 3, so it enters the lane and is skipped by
            // retriedCopyInLane; x3 is held behind the park at 3 (signals FAILED). x2 must emit no empty signal.
            gate.complete(Unit)
            eventually { sent.count { it.waitId == "w-x3" } >= 2 }

            val x2Signals = sent.filter { it.waitId == "w-x2" }
            x2Signals.assert().hasSize(1)
            x2Signals.single().result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            x2Signals.single().result.derived.assert().containsExactly("derived-1")
        }

    @Test
    fun `control - entry outside the saga filter still signals empty success and ends the chain`(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val reached = CompletableDeferred<Unit>()
        val failing = AtomicBoolean(true)
        val filter = SubscriptionFilter("shop", aggregates = setOf("cart"), events = setOf("shop.cart.Added"))
        val saga = Subscription.saga(SAGA, filter) { entry ->
            if (entry.version == 1 && failing.get()) error("x1 fails")
            HandledEntry.NOTHING
        }
        val runtime = startRuntime(gatedLog(holdAtVersion = 2, gate, reached), saga)

        appender.append("x")
        eventually { ledger.parked(SAGA_ID, cart("x")) != null }

        val plan = listOf(Hop.handled(SAGA, "shop"), Hop.committed("other"))
        appender.append(
            "x",
            events = listOf(EventRecord("shop.cart.Ignored", 1, "{}")),
            transport = waitTransport("w-x2", *plan.toTypedArray()),
        )
        reached.await()

        failing.set(false)
        runtime.retry(SAGA, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        // The retry itself signals the passed-over entry before the tail is released (#10766).
        eventually { sent.any { it.waitId == "w-x2" } }
        gate.complete(Unit)
        appender.append("x", transport = waitTransport("w-x3", Hop.handled(SAGA, "shop")))
        eventually { sent.any { it.waitId == "w-x3" } }

        val x2Signals = sent.filter { it.waitId == "w-x2" }
        x2Signals.assert().isNotEmpty()
        val state = WaitState(plan, "c-2")
        state.offer(committedRoot("c-2"))
        x2Signals.forEach { state.offer(it.result) }
        val outcome = state.outcome!!
        outcome.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        outcome.chainEnded.assert().isTrue()
        outcome.pending.assert().containsExactly(Hop.committed("other"))
    }

    @Test
    fun `control - replacing the runtime before the tail delivers x2 handles it again with the same derived command`():
        Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val reached = CompletableDeferred<Unit>()
        val failing = AtomicBoolean(true)
        val saga = Subscription.saga(SAGA, SubscriptionFilter("shop")) { entry ->
            if (entry.version == 1 && failing.get()) error("x1 fails")
            if (entry.version == 2) HandledEntry(listOf("derived-1")) else HandledEntry.NOTHING
        }
        val first = startRuntime(gatedLog(holdAtVersion = 2, gate, reached), saga)

        appender.append("x")
        eventually { ledger.parked(SAGA_ID, cart("x")) != null }

        val plan = listOf(Hop.handled(SAGA, "shop"), Hop.committed("other"))
        appender.append("x", transport = waitTransport("w-x2", *plan.toTypedArray()))
        reached.await()

        failing.set(false)
        first.retry(SAGA, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        first.stop()
        gate.complete(Unit)
        sent.clear()

        // New runtime starts from checkpoint 1 (before x2) and handles x2 live again, signalling derived-1.
        startRuntime(log, saga)
        eventually { sent.any { it.waitId == "w-x2" } }
        val result = sent.single { it.waitId == "w-x2" }.result
        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        result.derived.assert().containsExactly("derived-1")
    }

    @Test
    fun `coalesced subscription skips signalling a retried copy in the batch while signalling live and parked entries`():
        Unit = runBlocking {
        // Exercises LaneRuns.coalesced: pausing at currentEntry's ledger read lets x2 and x3 queue together behind
        // the retry in the lane. The retry handles x1 and x2 and stops at x3 (reparking at 3), so the lane pops
        // [x2, x3] as one coalesced batch: x2 is a retried copy (skipped, !parked -> silent), x3 is parked (-> FAILED).
        val failV1 = AtomicBoolean(true)
        val failV3 = AtomicBoolean(true)
        val reads = AtomicInteger()
        val pauseAtCurrent = CompletableDeferred<Unit>()
        val resumeCurrent = CompletableDeferred<Unit>()
        val pausingLedger = object : FailureLedger by ledger {
            override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
                row(subscription, ref)?.takeIf { it.parked }

            override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
                if (reads.incrementAndGet() == 3) {
                    pauseAtCurrent.complete(Unit)
                    resumeCurrent.await()
                }
                return ledger.row(subscription, ref)
            }
        }
        val projection = Subscription.coalescing(SAGA, SubscriptionFilter("shop"), FunctionKind.PROJECT) { entry ->
            if (entry.version == 1 && failV1.get()) error("x1 fails")
            if (entry.version == 3 && failV3.get()) error("x3 fails")
            HandledEntry.NOTHING
        }
        val runtime = startRuntime(log, projection, failureLedger = pausingLedger)

        appender.append("x")
        eventually { ledger.parked(SAGA_ID, cart("x")) != null }

        failV1.set(false)
        reads.set(0)
        val retrying = async { runtime.retry(SAGA, cart("x")) }
        pauseAtCurrent.await()

        appender.append("x", transport = waitTransport("w-x2", Hop.handled(SAGA, "shop")))
        appender.append("x", transport = waitTransport("w-x3", Hop.handled(SAGA, "shop")))
        eventually { runtime.positions().firstOrNull()?.inFlight == 2 }

        resumeCurrent.complete(Unit)
        retrying.await().assert().isEqualTo(RetryOutcome.PARKED)
        eventually { sent.count { it.waitId == "w-x3" } >= 2 }
        sent.count { it.waitId == "w-x2" }.assert().isEqualTo(1)
        sent.filter { it.waitId == "w-x3" }.forEach {
            it.result.status.assert().isEqualTo(CommandResult.Status.FAILED)
        }
    }

    private companion object {
        const val SAGA = "OrderSaga.onCart"
        val SAGA_ID = SubscriptionId("shop", SAGA)
    }
}
