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

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.carrying
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.committed
import me.ahoo.wow.runtime.overflown
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Design 04 §6 in one service: the stages, chains, duplicates and timeouts of waits (decisions D61–D65, D69).
 */
class WaitCoordinatorTest : WaitCoordinatorFixtures() {
    @Test
    fun `the default wait answers once the snapshot subscription has handled the commit`(): Unit = runBlocking {
        started()
        val gate = CompletableDeferred<Unit>().also { snapshotGate = it }
        val command = place()
        val result = async { coordinator.execute(order, command) }
        // The snapshot subscription holds the committed entry: what the wait answers on is held.
        eventually { snapshotHeld.get() == 1 }
        result.isCompleted.assert().isFalse()
        registry.size.assert().isEqualTo(1)
        gate.complete(Unit)
        val answered = withTimeout(5.seconds) { result.await() }
        answered.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        answered.hop.assert().isEqualTo(Hop.snapshot("shop"))
        answered.function.kind.assert().isEqualTo(FunctionKind.SYSTEM)
        answered.version.assert().isEqualTo(1)
        answered.commandId.assert().isEqualTo(command.id)
        snapshotted.assert().contains("${command.ref.id}@1")
        registry.size.assert().isEqualTo(0)
    }

    @Test
    fun `a wait beyond the node's bound is refused busy before its command runs (R3-4-3)`(): Unit = runBlocking {
        started()
        val gate = CompletableDeferred<Unit>().also { snapshotGate = it }
        val capped = coordinator(WaitOptions(maxRegistered = 1))
        val first = place()
        val held = async { capped.execute(order, first) }
        eventually { registry.size == 1 }
        val second = place()
        val refused = capped.execute(order, second)
        refused.status.assert().isEqualTo(CommandResult.Status.FAILED)
        refused.error!!.code.assert().isEqualTo(ResultCodes.BUSY)
        refused.hop.assert().isEqualTo(Hop.accepted("shop"))
        log.findByRequestId(second.ref, second.requestId).assert().isNull()
        // A COMMITTED wait is registered too, and the stream refuses it alike.
        capped.stream(order, place(wait = WaitPlan.COMMITTED)).toList().single().error!!.code
            .assert().isEqualTo(ResultCodes.BUSY)
        gate.complete(Unit)
        withTimeout(5.seconds) { held.await() }.hop.assert().isEqualTo(Hop.snapshot("shop"))
        registry.size.assert().isEqualTo(0)
        capped.execute(order, second).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        assertThrows<IllegalArgumentException> { WaitOptions(maxRegistered = 0) }
        WaitOptions().maxRegistered.assert().isEqualTo(WaitOptions.DEFAULT_MAX_REGISTERED)
    }

    @Test
    fun `a COMMITTED wait answers once the events are appended, and writes no wait context`(): Unit = runBlocking {
        started()
        snapshotGate = CompletableDeferred()
        val result = coordinator.execute(order, place(wait = WaitPlan.COMMITTED))
        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        result.hop.assert().isEqualTo(Hop.committed("shop"))
        result.function.kind.assert().isEqualTo(FunctionKind.COMMAND)
        result.function.name.assert().isEqualTo("Place")
        val partition = log.positionOf(result.ref, 1)!!.partition
        log.tail(partition).take(1).toList().single().transport.assert().isNull()
    }

    @Test
    fun `without a snapshot subscription the default wait is COMMITTED`(): Unit = runBlocking {
        val result = coordinator(WaitOptions(), SubscriptionDirectory.NONE).execute(order, place())
        result.hop.assert().isEqualTo(Hop.committed("shop"))
        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    @Test
    fun `an explicit snapshot wait without a snapshot subscription is rejected without executing`(): Unit =
        runBlocking {
            val coordinator = coordinator(WaitOptions(), SubscriptionDirectory.NONE)
            listOf(WaitPlan.SNAPSHOT, WaitPlan.of(Hop.committed(), Hop.snapshot("shop"))).forEach { wait ->
                val command = place(wait = wait)
                val result = coordinator.execute(order, command)
                result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
                result.error!!.code.assert().isEqualTo(ResultCodes.WAIT_INVALID)
                result.error!!.message.assert().contains("shop.order has no snapshot subscription")
                result.hop.assert().isEqualTo(Hop.accepted("shop"))
                log.findByRequestId(command.ref, command.requestId).assert().isNull()
            }
            registry.size.assert().isEqualTo(0)
        }

    @Test
    fun `an explicit snapshot wait is rejected for an aggregate whose snapshots are disabled`(): Unit = runBlocking {
        started()
        val ordersUnsnapshotted = object : SubscriptionDirectory by runtime {
            override fun covers(subscription: String, type: me.ahoo.wow.api.aggregate.AggregateType): Boolean =
                type != order.type && runtime.covers(subscription, type)
        }
        val coordinator = coordinator(WaitOptions(), ordersUnsnapshotted)
        val explicit = place(wait = WaitPlan.SNAPSHOT.within(5.seconds))
        coordinator.execute(order, explicit).error!!.code.assert().isEqualTo(ResultCodes.WAIT_INVALID)
        log.findByRequestId(explicit.ref, explicit.requestId).assert().isNull()
        val byDefault = coordinator.execute(order, place(wait = WaitPlan.DEFAULT.within(5.seconds)))
        byDefault.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        byDefault.hop.assert().isEqualTo(Hop.committed("shop"))
    }

    @Test
    fun `a rejection fails the wait at once`(): Unit = runBlocking {
        started()
        snapshotGate = CompletableDeferred()
        val result = withTimeout(2.seconds) { coordinator.execute(order, place(reject = true)) }
        result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        result.error!!.code.assert().isEqualTo("shop.order.refused")
        result.hop.assert().isEqualTo(Hop.committed("shop"))
        // A creation's rejection writes nothing, so it has no version.
        result.version.assert().isNull()
    }

    @Test
    fun `a rejection with events ends the wait at the rejection, at the version its events reached`(): Unit =
        runBlocking {
            started()
            val placed = place()
            coordinator.execute(order, placed).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            // The snapshot never handles the rejection's events: the wait does not wait for it.
            snapshotGate = CompletableDeferred()
            val cancel = Command("c-${sequence.incrementAndGet()}", "r-cancel", placed.ref, Cancel(withEvents = true))
            val rejected = withTimeout(2.seconds) { coordinator.execute(order, cancel) }
            rejected.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            rejected.error!!.code.assert().isEqualTo("shop.order.locked")
            rejected.hop.assert().isEqualTo(Hop.committed("shop"))
            rejected.version.assert().isEqualTo(2)
            rejected.results.assert().isEmpty()
            // A retry is answered as the same rejection, at the same version.
            val retried = withTimeout(2.seconds) { coordinator.execute(order, cancel) }
            retried.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            retried.version.assert().isEqualTo(2)
            retried.duplicate.assert().isTrue()
            // Without events, the version is the one the decision saw.
            val bare = Command("c-${sequence.incrementAndGet()}", "r-bare", placed.ref, Cancel(withEvents = false))
            withTimeout(2.seconds) { coordinator.execute(order, bare) }.version.assert().isEqualTo(2)
        }

    @Test
    fun `the server caps the timeout a caller asks for`(): Unit = runBlocking {
        started()
        snapshotGate = CompletableDeferred()
        val capped = coordinator(WaitOptions(maxTimeout = 150.milliseconds, defaultTimeout = 150.milliseconds))
        val result = withTimeout(
            5.seconds
        ) { capped.execute(order, place(wait = WaitPlan.SNAPSHOT.within(60.seconds))) }
        result.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
    }

    @Test
    fun `a subscription that parks the aggregate fails the wait`(): Unit = runBlocking {
        started()
        val result = withTimeout(5.seconds) {
            coordinator.execute(order, place(wait = WaitPlan.of(Hop.handled("order.failing"))))
        }
        result.status.assert().isEqualTo(CommandResult.Status.FAILED)
        result.error!!.code.assert().isEqualTo(ResultCodes.SUBSCRIPTION_PARKED)
        result.hop.assert().isEqualTo(Hop.handled("order.failing", "shop"))
    }

    @Test
    fun `a subscription whose event filter passes over the commit reaches its hop at once`(): Unit = runBlocking {
        started()
        val result = coordinator.execute(order, place(wait = WaitPlan.of(Hop.handled("order.cancel.projector"))))
        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        result.hop.assert().isEqualTo(Hop.handled("order.cancel.projector", "shop"))
    }

    @Test
    fun `a root hop naming a subscription that does not cover the aggregate is rejected without executing`(): Unit =
        runBlocking {
            started()
            val command = place(wait = WaitPlan.of(Hop.handled("stock.projector")))
            val refused = coordinator.execute(order, command)
            refused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            refused.error!!.code.assert().isEqualTo(ResultCodes.WAIT_INVALID)
            refused.error!!.message.assert().contains("does not handle commits of ${order.type}")
            log.findByRequestId(command.ref, command.requestId).assert().isNull()
            // After a saga, the derived command may target stock, so stock.projector is admitted and reached.
            val chained = coordinator.execute(
                order,
                place(items = 1, wait = WaitPlan.of(Hop.handled("order.saga"), Hop.handled("stock.projector"))),
            )
            chained.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            chained.hop.assert().isEqualTo(Hop.handled("stock.projector", "shop"))
        }

    @Test
    fun `a command that changed nothing reaches its later hops at once`(): Unit = runBlocking {
        started()
        val placed = place(wait = WaitPlan.COMMITTED)
        coordinator.execute(order, placed)
        snapshotGate = CompletableDeferred()
        val touch = Command("c-touch", "r-touch", placed.ref, Touch())
        val result = withTimeout(2.seconds) { coordinator.execute(order, touch) }
        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        result.hop.assert().isEqualTo(Hop.snapshot("shop"))
        result.version.assert().isEqualTo(1)
    }

    @Test
    fun `an invalid chain is rejected without executing the command, and counted as a refusal`(): Unit = runBlocking {
        started()
        // #7318: the refusals' metric counts it, as the other refusals before the kernel.
        val refused = CopyOnWriteArrayList<String>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is ObservedEvent.Refused) refused += "${event.type} ${event.code}"
            }
        }
        val coordinator = WaitCoordinator(executor, registry, runtime, signals, origin, observer = observer)
        val command = place(wait = WaitPlan.of(Hop.snapshot(), Hop.committed()))
        val result = coordinator.execute(order, command)
        refused.assert().containsExactly("${order.type} ${ResultCodes.WAIT_INVALID}")
        result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        result.error!!.code.assert().isEqualTo(ResultCodes.WAIT_INVALID)
        result.hop.assert().isEqualTo(Hop.accepted("shop"))
        log.findByRequestId(command.ref, command.requestId).assert().isNull()
    }

    @Test
    fun `a duplicate request reaches the snapshot when its checkpoint has passed the commit`(): Unit = runBlocking {
        started()
        val first = place()
        val answered = coordinator.execute(order, first)
        answered.hop.assert().isEqualTo(Hop.snapshot("shop"))
        answered.results.assert().isEqualTo(mapOf(ITEMS to 0))
        val retry = first.copyWith(id = "c-retry")
        val result = coordinator.execute(order, retry)
        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        result.duplicate.assert().isTrue()
        result.hop.assert().isEqualTo(Hop.snapshot("shop"))
        result.function.kind.assert().isEqualTo(FunctionKind.SYSTEM)
        // The results are not persisted (D49): only the first commit answered them.
        result.results.assert().isEmpty()
    }

    @Test
    fun `a duplicate request stops at COMMITTED when the snapshot cannot be told to have handled it`(): Unit =
        runBlocking {
            started()
            snapshotGate = CompletableDeferred()
            val first = place(wait = WaitPlan.COMMITTED)
            coordinator.execute(order, first)
            val result = withTimeout(
                2.seconds
            ) { coordinator.execute(order, first.copyWith(id = "c-retry", wait = WaitPlan.SNAPSHOT)) }
            result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            result.duplicate.assert().isTrue()
            result.hop.assert().isEqualTo(Hop.committed("shop"))
            result.version.assert().isEqualTo(1)
        }

    @Test
    fun `a duplicate request on a parked aggregate stops at COMMITTED`(): Unit = runBlocking {
        started()
        val first = place(wait = WaitPlan.of(Hop.handled("order.failing")))
        coordinator.execute(order, first).status.assert().isEqualTo(CommandResult.Status.FAILED)
        eventually {
            runtime.hasHandled(
                "order.failing",
                log.findByRequestId(first.ref, first.requestId).committed()!!
            ).not()
        }
        val result = coordinator.execute(order, first.copyWith(id = "c-retry"))
        result.duplicate.assert().isTrue()
        result.hop.assert().isEqualTo(Hop.committed("shop"))
    }

    @Test
    fun `a chain into a context the node does not know is let through and times out at the hop it reached`(): Unit =
        runBlocking {
            started()
            val shopOnly = object : SubscriptionDirectory by runtime {
                override fun hasContext(context: String): Boolean = context == "shop"
            }
            // The saga's commands are the shop's: a chain that expects them in the payment context is wrong.
            val unknown = Hop.committed("payment")
            val plan = WaitPlan.of(Hop.committed(), Hop.handled("order.saga"), unknown)
            val sagaHop = Hop.handled("order.saga", "shop")
            // The deadline passes once the saga's hop is reached, however long it took (#6825).
            val lenient =
                WaitCoordinator(executor, registry, shopOnly, signals, origin, WaitOptions(), deadlines = held)
            val results = held.timedOut(lenient.stream(order, place(wait = plan, items = 1))) { it.hop == sagaHop }
            val result = results.last()
            result.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
            result.hop.assert().isEqualTo(sagaHop)
            // With unknown contexts rejected, the plan is invalid and the command does not run.
            val strict = coordinator(WaitOptions(unknownContexts = UnknownContexts.REFUSE), shopOnly)
            strict.execute(order, place(wait = plan)).error!!.code.assert().isEqualTo(ResultCodes.WAIT_INVALID)
        }

    @Test
    fun `a signal for a wait on another node goes to the remote sender`(): Unit = runBlocking {
        val sent = CopyOnWriteArrayList<String>()
        val sender = LocalSignalSender(
            "node-1",
            registry
        ) { origin, signal, _ -> sent += "${origin.node}:${signal.waitId}" }
        val result = CommandResult(
            commandId = "c-1",
            requestId = "r-1",
            correlationId = "c-1",
            ref = order.type.ref("t", "o-1"),
            hop = Hop.committed("shop"),
            function = commandFunction(order, place()),
            status = CommandResult.Status.SUCCEEDED,
            signalTime = 1L,
        )
        sender.send(
            Origin("shop", "node-2"),
            WaitSignal(waitId = "w-9", result = result),
            Long.MAX_VALUE
        )
        sender.send(origin, WaitSignal(waitId = "w-8", result = result), Long.MAX_VALUE)
        sent.assert().containsExactly("node-2:w-9")
    }

    @Test
    fun `a streamed wait whose execution throws after acceptance ends with a failed result, not a failed flow`(): Unit =
        runBlocking {
            listOf(
                Triple(
                    StorageUnavailableException("The checkpoint store is down."),
                    FrameworkCodes.STORAGE_UNAVAILABLE,
                    "A store was unavailable after the command was accepted; retry it with its request id.",
                ),
                Triple(
                    IllegalStateException("The checkpoint does not read."),
                    FrameworkCodes.COMMAND_UNKNOWN,
                    "The command's execution failed after it was accepted: whether it committed is unknown; retry " +
                        "it with its request id.",
                ),
            ).forEachIndexed { index, (failure, code, detail) ->
                val (coordinator, duplicate) = committedOverFailing(index, failure)
                // Without an event stream's StreamedWait, the flow fails, as the JSON answer's mapping expects.
                val thrown = runCatching { coordinator.stream(order, duplicate()).toList() }.exceptionOrNull()
                generateSequence(thrown) { it.cause }.any { it === failure }.assert().isTrue()
                // With one, the stream's head is sent at acceptance, and the wait ends with a result instead.
                val accepted = AtomicBoolean()
                val results = withContext(StreamedWait { accepted.set(true) }) {
                    coordinator.stream(order, duplicate()).toList()
                }
                accepted.get().assert().isTrue()
                val last = results.last()
                last.status.assert().isEqualTo(CommandResult.Status.FAILED)
                last.hop.stage.assert().isEqualTo(Stage.COMMITTED)
                last.error!!.code.assert().isEqualTo(code)
                // The client's detail names neither the failure nor the store: the node's log does.
                last.error!!.message.assert().isEqualTo(detail)
                registry.size.assert().isZero()
            }
        }

    @Test
    fun `a fatal error after acceptance fails a streamed wait's flow, as it fails any other work`(): Unit =
        runBlocking {
            val fatal = OutOfMemoryError("The heap is exhausted.")
            val (coordinator, duplicate) = committedOverFailing(0, fatal)
            val accepted = AtomicBoolean()
            val thrown = runCatching {
                withContext(StreamedWait { accepted.set(true) }) { coordinator.stream(order, duplicate()).toList() }
            }.exceptionOrNull()
            // Not a FAILED result and a warning: the error reaches the node as NodeFatals expects it (#6817).
            generateSequence(thrown) { it.cause }.any { it === fatal }.assert().describedAs("$thrown").isTrue()
            accepted.get().assert().isTrue()
            registry.size.assert().isZero()
        }

    @Test
    fun `a fatal error below a failure after acceptance fails the flow too, any other failure ends it FAILED`(): Unit =
        runBlocking {
            suspend fun streamed(index: Int, failure: Throwable): Result<List<CommandResult>> {
                val (coordinator, duplicate) = committedOverFailing(index, failure)
                return runCatching {
                    withContext(StreamedWait {}) { coordinator.stream(order, duplicate()).toList() }
                }
            }
            carrying(OutOfMemoryError("heap")).forEachIndexed { index, failure ->
                streamed(index, failure).exceptionOrNull().assert().describedAs(failure.toString())
                    .isInstanceOf(OutOfMemoryError::class.java).hasMessage("heap")
            }
            streamed(2, overflown()).getOrThrow().last().status.assert().isEqualTo(CommandResult.Status.FAILED)
            registry.size.assert().isZero()
        }

    /**
     * A coordinator whose directory's progress reads throw [failure], once it committed `o-dup-[index]`, and the
     * command again: a duplicate, with the same request id, whose plan names its own context's handled hop, so it
     * reads that progress after its acceptance (#6817).
     */
    private suspend fun committedOverFailing(index: Int, failure: Throwable): Pair<WaitCoordinator, () -> Command<*>> {
        val failing = object : SubscriptionDirectory by runtime {
            override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = throw failure
        }
        val coordinator = coordinator(WaitOptions(), failing)
        val (id, requestId) = "o-dup-$index" to "r-dup-$index"
        val first = coordinator.execute(order, place(id, requestId = requestId, wait = WaitPlan.of(Hop.committed())))
        first.status.assert().describedAs("$first").isEqualTo(CommandResult.Status.SUCCEEDED)
        val plan = WaitPlan.of(Hop.committed(), Hop.handled("order.saga"))
        return coordinator to { place(id, requestId = requestId, wait = plan) }
    }

    @Test
    fun `COMMITTED fast path preserves execute and stream parity and releases registry reservation`(): Unit =
        runBlocking {
            started()
            val executed = coordinator.execute(order, place("o-fast-1", wait = WaitPlan.COMMITTED))
            executed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            executed.hop.assert().isEqualTo(Hop.committed("shop"))
            registry.size.assert().isZero()

            val streamed = coordinator.stream(order, place("o-fast-2", wait = WaitPlan.COMMITTED)).toList()
            streamed.size.assert().isEqualTo(1)
            streamed.single().status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            streamed.single().hop.assert().isEqualTo(Hop.committed("shop"))
            registry.size.assert().isZero()

            // Duplicate request on COMMITTED fast path still returns SUCCEEDED with duplicate = true.
            val dupCmd = place("o-fast-3", requestId = "r-fast-dup", wait = WaitPlan.COMMITTED)
            coordinator.execute(order, dupCmd).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val dupResult = coordinator.execute(order, dupCmd)
            dupResult.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            dupResult.duplicate.assert().isTrue()
            registry.size.assert().isZero()
        }

    @Test
    fun `closing coordinator wakes in-flight and pre-closed COMMITTED waits with cancellation and releases slot`(): Unit =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val blockingRouter = CommandRouter { _, _, _, _ ->
                entered.complete(Unit)
                gate.await()
                error("unreachable")
            }
            val closing = WaitCoordinator(
                Executor(Kernel(log)),
                registry,
                runtime,
                LocalSignalSender(origin.node, registry),
                origin,
                router = blockingRouter,
            )

            // 1. In-flight COMMITTED wait wakes promptly on close() instead of waiting for deadline.
            val inflight = async {
                runCatching { closing.execute(order, place("o-close-1", wait = WaitPlan.COMMITTED)) }
            }
            entered.await()
            closing.close()
            val inflightFailure = withTimeout(5.seconds) { inflight.await() }.exceptionOrNull()
            (inflightFailure is CancellationException).assert().describedAs("$inflightFailure").isTrue()
            registry.size.assert().isZero()

            // 2. Pre-closed coordinator fails immediately on COMMITTED fast path and releases slot.
            val preClosedFailure = withTimeout(5.seconds) {
                runCatching { closing.execute(order, place("o-close-2", wait = WaitPlan.COMMITTED)) }.exceptionOrNull()
            }
            (preClosedFailure is CancellationException).assert().describedAs("$preClosedFailure").isTrue()
            registry.size.assert().isZero()
        }

    @Test
    fun `COMMITTED fast path handles immediate completion and immediate failure`(): Unit = runBlocking {
        val unconfined = WaitCoordinator(
            Executor(Kernel(log)),
            registry,
            runtime,
            LocalSignalSender(origin.node, registry),
            origin,
            executionContext = kotlinx.coroutines.Dispatchers.Unconfined,
        )
        unconfined.validatePlan(place(wait = WaitPlan.COMMITTED)).assert().isNull()
        unconfined.validatePlan(place(wait = WaitPlan.of(Hop.handled("missing")))).assert().isNotNull()
        val fast = unconfined.execute(order, place("o-imm-1", wait = WaitPlan.COMMITTED))
        fast.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        registry.size.assert().isZero()

        // Truly synchronous router completes CommittedState BEFORE await() runs (covers immediate delivery path).
        val syncSuccess = WaitCoordinator(
            Executor(Kernel(log)),
            registry,
            runtime,
            LocalSignalSender(origin.node, registry),
            origin,
            router = CommandRouter { _, cmd, _, _ ->
                Settlement(reachedResult(cmd, commandFunction(order, cmd), Hop.committed("shop"), 0L))
            },
            executionContext = kotlinx.coroutines.Dispatchers.Unconfined,
        )
        val syncResult = syncSuccess.execute(order, place("o-sync-1", wait = WaitPlan.COMMITTED))
        syncResult.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        registry.size.assert().isZero()
        syncSuccess.close()

        val immErr = IllegalStateException("immediate boom")
        val failingSync = WaitCoordinator(
            Executor(Kernel(log)),
            registry,
            runtime,
            LocalSignalSender(origin.node, registry),
            origin,
            router = CommandRouter { _, _, _, _ -> throw immErr },
            executionContext = kotlinx.coroutines.Dispatchers.Unconfined,
        )
        val caughtErr = runCatching {
            failingSync.execute(order, place("o-imm-2", wait = WaitPlan.COMMITTED))
        }.exceptionOrNull()
        generateSequence(caughtErr) { it.cause }.any { it === immErr }.assert().isTrue()
        registry.size.assert().isZero()
        unconfined.close()
        failingSync.close()
    }

    @Test
    fun `COMMITTED fast path propagates fatal errors and logs late failures after timeout`(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val fatal = AssertionError("fatal boom")
        val fatalCoord = WaitCoordinator(
            Executor(Kernel(log)),
            registry,
            runtime,
            LocalSignalSender(origin.node, registry),
            origin,
            router = CommandRouter { _, _, _, _ ->
                entered.complete(Unit)
                gate.await()
                throw fatal
            },
        )
        val suspendedFatal = async {
            runCatching { fatalCoord.execute(order, place("o-fatal-1", wait = WaitPlan.COMMITTED)) }
        }
        entered.await()
        gate.complete(Unit)
        val fatalCaught = withTimeout(5.seconds) { suspendedFatal.await() }.exceptionOrNull()
        generateSequence(fatalCaught) { it.cause }.any { it === fatal }.assert().isTrue()
        registry.size.assert().isZero()

        val lateGate = CompletableDeferred<Unit>()
        val lateEntered = CompletableDeferred<Unit>()
        val lateCoord = WaitCoordinator(
            Executor(Kernel(log)),
            registry,
            runtime,
            LocalSignalSender(origin.node, registry),
            origin,
            router = CommandRouter { _, _, _, _ ->
                lateEntered.complete(Unit)
                lateGate.await()
                throw IllegalStateException("late boom")
            },
        )
        val timedOut = lateCoord.execute(
            order,
            place("o-late-err", wait = WaitPlan.COMMITTED.within(50.milliseconds)),
        )
        timedOut.status.assert().isEqualTo(CommandResult.Status.FAILED)
        timedOut.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
        lateEntered.await()
        lateGate.complete(Unit)
        lateCoord.join()
        registry.size.assert().isZero()
        fatalCoord.close()
        lateCoord.close()
    }

    @Test
    fun `CommittedState routes pre-cancelled late outcomes and rejects duplicate completions`() {
        val cmd = place("o-state-1", wait = WaitPlan.COMMITTED)
        val settlement = Settlement(reachedResult(cmd, commandFunction(order, cmd), Hop.committed("shop"), 0L))

        val dupState = CommittedState()
        dupState.complete(settlement).assert().isTrue()
        dupState.complete(settlement).assert().isFalse()

        val cancelled = mockk<CancellableContinuation<Settlement?>>(relaxed = true) {
            every { isActive } returns false
            every { isCancelled } returns true
        }
        val lateValues = mutableListOf<Any>()
        for (pre in listOf(
            settlement,
            CommittedFailure(IllegalStateException("late ex")),
            CommittedFailure(CancellationException("late cancel")),
        )) {
            val st = CommittedState()
            st.complete(pre).assert().isTrue()
            st.await(cancelled) { lateValues += it }
        }
        lateValues.size.assert().isEqualTo(3)

        var active = true
        val cancellingWaiter = mockk<CancellableContinuation<Settlement?>>(relaxed = true) {
            every { isActive } answers { active }
            every { isCancelled } answers { !active }
        }
        val st2 = CommittedState()
        st2.await(cancellingWaiter) {}
        active = false
        st2.complete(settlement).assert().isFalse()

        // Active continuation receiving pre-stored settlement resumes immediately without suspending.
        var resumed: Settlement? = null
        val activeCont = mockk<CancellableContinuation<Settlement?>>(relaxed = true) {
            every { isActive } returns true
            every { isCancelled } returns false
            every { resumeWith(any()) } answers { resumed = firstArg<Result<Settlement?>>().getOrNull() }
        }
        val st3 = CommittedState()
        st3.complete(settlement).assert().isTrue()
        st3.await(activeCont) {}
        (resumed === settlement).assert().isTrue()

        // Waiter cancelled mid-resume reports false so caller handles late outcome.
        var midCancelled = false
        val racingWaiter = mockk<CancellableContinuation<Settlement?>>(relaxed = true) {
            every { isActive } returns true
            every { isCancelled } answers { midCancelled }
            every { resumeWith(any()) } answers { midCancelled = true }
        }
        val st4 = CommittedState()
        st4.await(racingWaiter) {}
        st4.complete(settlement).assert().isFalse()
    }

    @Test
    fun `handleLateCommitted logs settlement and exception, ignores cancellation, and rethrows fatal Throwable`() {
        val fastPath = CommittedWaitFastPath(
            registry,
            CommandRouter.LOCAL,
            WaitOptions(),
            java.time.Clock.systemUTC(),
            Observer.NONE,
            WaitDeadlines.SHARDED,
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()),
            origin,
            { _, _, _ -> error("not called") },
            AcceptedCommands("shop", { null }),
        )
        val cmd = place("o-late-1", wait = WaitPlan.COMMITTED)
        val settlement = Settlement(reachedResult(cmd, commandFunction(order, cmd), Hop.committed("shop"), 0L))
        fastPath.handleLateCommitted(cmd, settlement)
        fastPath.handleLateCommitted(cmd, CommittedFailure(IllegalStateException("late")))
        fastPath.handleLateCommitted(cmd, CommittedFailure(CancellationException("cancelled")))
        val fatalErr = AssertionError("late fatal")
        assertThrows<AssertionError> {
            fastPath.handleLateCommitted(cmd, CommittedFailure(fatalErr))
        }
    }

    @Test
    fun `COMMITTED fast path rethrows late fatal Error after waiter timed out`(): Unit = runBlocking {
        val uncaught = CompletableDeferred<Throwable>()
        val handler = kotlinx.coroutines.CoroutineExceptionHandler { _, t -> uncaught.complete(t) }
        val fatalGate = CompletableDeferred<Unit>()
        val fatalEntered = CompletableDeferred<Unit>()
        val lateFatal = AssertionError("late fatal")
        val fatalCoord = WaitCoordinator(
            Executor(Kernel(log)),
            registry,
            runtime,
            LocalSignalSender(origin.node, registry),
            origin,
            executionContext = kotlinx.coroutines.Dispatchers.Default + handler,
            router = CommandRouter { _, _, _, _ ->
                fatalEntered.complete(Unit)
                fatalGate.await()
                throw lateFatal
            },
        )
        val timed = fatalCoord.execute(order, place("o-late-fatal", wait = WaitPlan.COMMITTED.within(50.milliseconds)))
        timed.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
        fatalEntered.await()
        fatalGate.complete(Unit)
        (withTimeout(5.seconds) { uncaught.await() } === lateFatal).assert().isTrue()
        fatalCoord.close()
    }
}
