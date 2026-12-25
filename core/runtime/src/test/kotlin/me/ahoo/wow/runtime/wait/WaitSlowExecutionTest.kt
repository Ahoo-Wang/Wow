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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.committed
import me.ahoo.wow.runtime.subscription.eventually
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Executions that outlive or race their wait: joined and closed by the coordinator, bounded by the deadline as forwards
 * are, never cancelled by a waiter that leaves, and only logged when they fail after it.
 */
class WaitSlowExecutionTest : WaitCoordinatorFixtures() {
    private fun placeSlowly(wait: WaitPlan, id: String = "o-${sequence.incrementAndGet()}") =
        Command("c-$id", "r-$id", order.type.ref("t", id), PlaceSlowly(), wait = wait)

    /** A retry of [command], with its request id: the kernel answers it from the commit, if there is one. */
    private suspend fun retried(coordinator: WaitCoordinator, command: Command<*>): CommandResult {
        eventually { log.findByRequestId(command.ref, command.requestId) != null }
        return coordinator.execute(order, command.copyWith(id = "${command.id}-retry", wait = WaitPlan.COMMITTED))
    }

    @Test
    fun `join waits for an execution that outlived its wait, which settles normally`(): Unit = runBlocking {
        started()
        val command = placeSlowly(WaitPlan.COMMITTED.within(100.milliseconds))
        coordinator.execute(order, command).hop.assert().isEqualTo(Hop.accepted("shop"))
        coordinator.executing.assert().isEqualTo(1)
        // Started at once: the join has found the execution, which the decide gate holds, before the check.
        val joining = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { coordinator.join() }
        joining.isCompleted.assert().isFalse()

        decideGate.complete(Unit)
        withTimeout(5.seconds) { joining.await() }
        coordinator.executing.assert().isEqualTo(0)
        log.findByRequestId(command.ref, command.requestId).committed()!!.version.assert().isEqualTo(1)
        coordinator.join()
    }

    @Test
    fun `close cancels what still executes`(): Unit = runBlocking {
        started()
        val command = placeSlowly(WaitPlan.COMMITTED.within(100.milliseconds))
        coordinator.execute(order, command).hop.assert().isEqualTo(Hop.accepted("shop"))
        coordinator.close()
        eventually { coordinator.executing == 0 }
        decideGate.complete(Unit)
        log.findByRequestId(command.ref, command.requestId).assert().isNull()
    }

    @Test
    fun `the deadline bounds a slow execution, which still commits and answers a retry`(): Unit = runBlocking {
        started()
        val command = placeSlowly(WaitPlan.COMMITTED.within(200.milliseconds))
        val emitted = withTimeout(5.seconds) { coordinator.stream(order, command).toList() }
        val timedOut = emitted.single()
        timedOut.status.assert().isEqualTo(CommandResult.Status.FAILED)
        timedOut.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
        timedOut.error!!.message.assert().isEqualTo(
            "The wait timed out at accepted(shop), before the command's outcome was known.",
        )
        timedOut.hop.assert().isEqualTo(Hop.accepted("shop"))
        timedOut.version.assert().isNull()
        registry.size.assert().isEqualTo(0)
        log.findByRequestId(command.ref, command.requestId).assert().isNull()

        decideGate.complete(Unit)
        val retry = retried(coordinator, command)
        retry.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        retry.duplicate.assert().isTrue()
        retry.hop.assert().isEqualTo(Hop.committed("shop"))
        retry.version.assert().isEqualTo(1)
    }

    @Test
    fun `a slow execution settled before the deadline answers as usual`(): Unit = runBlocking {
        started()
        val result = background.async { coordinator.execute(order, placeSlowly(WaitPlan.COMMITTED)) }
        deciding.await()
        // Held while it decides: nothing under the deadline answers it before it settles.
        result.isCompleted.assert().isFalse()
        decideGate.complete(Unit)
        val answered = withTimeout(5.seconds) { result.await() }
        answered.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        answered.hop.assert().isEqualTo(Hop.committed("shop"))
        answered.version.assert().isEqualTo(1)
    }

    @Test
    fun `a command answered as JSON settles in its caller's coroutine, with no scope and no child`(): Unit =
        runBlocking {
            started()
            // An event stream's element in its caller's context: stream and relay read it, execute never (#6817).
            val accepted = AtomicBoolean()
            val answering = background.async(StreamedWait { accepted.set(true) }) {
                coordinator.execute(order, placeSlowly(WaitPlan.COMMITTED))
            }
            deciding.await()
            // While the command decides: execute's own coroutine, its withContext's, settles it with no child.
            answering.children.single().children.toList().assert().isEmpty()
            decideGate.complete(Unit)
            withTimeout(5.seconds) { answering.await() }.hop.assert().isEqualTo(Hop.committed("shop"))
            accepted.get().assert().isFalse()
        }

    @Test
    fun `a forward that does not settle by the deadline times out at ACCEPTED, and the owner still commits`(): Unit =
        runBlocking {
            started()
            val owner = CompletableDeferred<Unit>()
            val forwarding = WaitCoordinator(
                executor,
                registry,
                runtime,
                signals,
                origin,
                WaitOptions(),
                router = { _, _, _, local ->
                    owner.await()
                    local()
                },
            )
            val command = place(wait = WaitPlan.of(Hop.accepted(), Hop.committed()).within(200.milliseconds))
            val emitted = withTimeout(5.seconds) { forwarding.stream(order, command).toList() }
            emitted.map { it.hop }.assert().containsExactly(Hop.accepted("shop"), Hop.accepted("shop"))
            emitted.first().status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            emitted.last().error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)

            owner.complete(Unit)
            val retry = retried(forwarding, command)
            retry.duplicate.assert().isTrue()
            retry.version.assert().isEqualTo(1)
        }

    @Test
    fun `an event stream that leaves while its command decides leaves it running, its wait unregistered`(): Unit =
        runBlocking {
            started()
            val command = placeSlowly(WaitPlan.COMMITTED)
            // #6817: the stream's command settles in a child of its collection, which leaving cancels.
            val streaming = background.async(StreamedWait {}) { coordinator.stream(order, command).toList() }
            deciding.await()
            streaming.cancel()
            eventually { registry.size == 0 }
            decideGate.complete(Unit)
            retried(coordinator, command).duplicate.assert().isTrue()
        }

    @Test
    fun `an event stream whose deadline passes while its command decides ends at ACCEPTED, and the command commits`():
        Unit = runBlocking {
        started()
        val command = placeSlowly(WaitPlan.of(Hop.accepted(), Hop.committed()))
        // #6817: its results drain while the command settles, so a named ACCEPTED is emitted, and the deadline passed,
        // at once; a JSON answer's would wait for the decision the gate holds.
        val results = withContext(StreamedWait {}) {
            held.timedOut(holding.stream(order, command)) { it.hop.stage == Stage.ACCEPTED }
        }
        results.map { it.status }.assert().containsExactly(CommandResult.Status.SUCCEEDED, CommandResult.Status.FAILED)
        results.last().error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
        results.last().hop.assert().isEqualTo(Hop.accepted("shop"))
        registry.size.assert().isZero()
        decideGate.complete(Unit)
        retried(holding, command).duplicate.assert().isTrue()
    }

    @Test
    fun `a waiter that leaves does not cancel the execution`(): Unit = runBlocking {
        started()
        val command = placeSlowly(WaitPlan.COMMITTED)
        val waiter = background.async { coordinator.execute(order, command) }
        deciding.await()
        waiter.cancel()
        eventually { registry.size == 0 }
        decideGate.complete(Unit)
        retried(coordinator, command).duplicate.assert().isTrue()
    }

    @Test
    fun `an execution that fails after its wait timed out is only logged`(): Unit = runBlocking {
        val failing = CompletableDeferred<Unit>()
        val broken = WaitCoordinator(
            executor,
            registry,
            SubscriptionDirectory.NONE,
            signals,
            origin,
            WaitOptions(),
            router = { _, _, _, _ ->
                failing.await()
                error("The owner is gone.")
            },
        )
        val result = broken.execute(order, place(wait = WaitPlan.COMMITTED.within(100.milliseconds)))
        result.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
        failing.complete(Unit)
        // The execution logs the failure, with nobody to answer, before it ends.
        withTimeout(5.seconds) { broken.join() }
        // While waited for, the failure is the caller's.
        val failingNow = WaitCoordinator(
            executor,
            registry,
            SubscriptionDirectory.NONE,
            signals,
            origin,
            WaitOptions(),
            router = { _, _, _, _ -> error("The owner is gone.") },
        )
        runCatching { failingNow.execute(order, place(wait = WaitPlan.COMMITTED)) }
            .exceptionOrNull()!!.message.assert().isEqualTo("The owner is gone.")
        registry.size.assert().isEqualTo(0)
    }

    @Test
    fun `a rejection settling after its waiter had gone logs only the error code, never the message`(): Unit =
        runBlocking {
            data class RejectSlowly(val marker: String)

            started()
            val plans = listOf(
                WaitPlan.COMMITTED.within(100.milliseconds),
                WaitPlan.of(Hop.committed("shop"), Hop.handled("wow.snapshot", "shop")).within(100.milliseconds),
            )
            for ((index, plan) in plans.withIndex()) {
                val marker = "secret-late-rejection-marker-$index"
                val gate = CompletableDeferred<Unit>()
                val entered = CompletableDeferred<Unit>()
                val rejecting = aggregate<Order>("shop", "order") {
                    initial { Order(it.id) }
                    decideSuspending<RejectSlowly>(Creation.ALLOWED) { _, body ->
                        entered.complete(Unit)
                        gate.await()
                        Decision.reject("shop.order.denied", body.marker)
                    }
                }
                val id = "o-late-reject-$index"
                val command = Command("c-$id", "r-$id", rejecting.type.ref("t", id), RejectSlowly(marker), wait = plan)
                LoggedEvents.of(WaitCoordinator::class.java.name).use { logged ->
                    val answer = background.async { coordinator.execute(rejecting, command) }
                    withTimeout(5.seconds) { entered.await() }
                    val timedOut = withTimeout(5.seconds) { answer.await() }
                    timedOut.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
                    gate.complete(Unit)
                    withTimeout(5.seconds) { coordinator.join() }
                    eventually {
                        logged.messages.any {
                            "Command ${command.id} on ${command.ref} settled REJECTED after its waiter had gone: " +
                                "shop.order.denied" == it
                        }
                    }
                    logged.messages.joinToString("\n").assert().doesNotContain(marker)
                }
            }
        }
}
