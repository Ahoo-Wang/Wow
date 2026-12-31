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
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import java.util.concurrent.Executor as JavaExecutor

/**
 * Every command execution site in [WaitCoordinator]'s `executions` scope ([WaitCoordinator] `settle`,
 * [InheritedWaits.call], and [RelayedSends.sendThrough]) records fatal [VirtualMachineError]s on [NodeFatals] whether
 * the waiter is active, timed out, or cancelled, while leaving non-fatal [StackOverflowError] unrecorded (#11135).
 */
class WaitFatalsTest : WaitCoordinatorFixtures() {
    private val multiHop = WaitPlan.of(Hop.accepted("shop"), Hop.committed("shop")).within(1.minutes)
    private val committedOneMin = WaitPlan.COMMITTED.within(1.minutes)

    private fun fatals(): Pair<NodeFatals, CopyOnWriteArrayList<ObservedEvent>> {
        val events = CopyOnWriteArrayList<ObservedEvent>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is ObservedEvent.Fatal) events += event
            }
        }
        return NodeFatals("node-1", observer) to events
    }

    private fun coordinator(
        fatals: NodeFatals,
        router: CommandRouter = CommandRouter.LOCAL,
        deadlines: WaitDeadlines = WaitDeadlines.SHARDED,
        executionContext: CoroutineContext = Dispatchers.Default + fatals.contextOf(Component.EXECUTOR, "shop"),
    ): WaitCoordinator = WaitCoordinator(
        Executor(Kernel(log)),
        registry,
        runtime,
        LocalSignalSender(origin.node, registry),
        origin,
        router = router,
        executionContext = executionContext,
        deadlines = deadlines,
    )

    private fun relay(onSend: suspend (Command<*>, WaitContext?) -> Unit): CommandRelay = object : CommandRelay {
        override val topic: String = "shop.commands"
        override suspend fun send(command: Command<*>, wait: WaitContext?) = onSend(command, wait)
    }

    private fun assertRecorded(fatals: NodeFatals, events: List<ObservedEvent>, errorClass: Class<out Throwable>) {
        fatals.isFatal.assert().isTrue()
        fatals.count.assert().isEqualTo(1)
        val first = checkNotNull(fatals.first)
        first.component.assert().isEqualTo(Component.EXECUTOR)
        first.name.assert().isEqualTo("shop")
        first.error.assert().isEqualTo(errorClass.name)
        events.assert().containsExactly(ObservedEvent.Fatal(Component.EXECUTOR, "shop", errorClass.name))
    }

    private suspend fun verifyActiveRouterFatal(invoke: suspend (WaitCoordinator) -> Unit) {
        val (fatals, events) = fatals()
        val coord = coordinator(fatals, router = CommandRouter { _, _, _, _ -> throw OutOfMemoryError("active") })
        try {
            assertThrows<OutOfMemoryError> { runBlocking { invoke(coord) } }
            coord.join()
            assertRecorded(fatals, events, OutOfMemoryError::class.java)
        } finally {
            coord.close()
        }
    }

    private suspend fun verifyTimedOutRouterFatal(invoke: suspend (WaitCoordinator) -> CommandResult) {
        val (fatals, events) = fatals()
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val held = HeldDeadlines()
        val coord = coordinator(
            fatals,
            router = CommandRouter { _, _, _, _ ->
                entered.complete(Unit)
                gate.await()
                throw OutOfMemoryError("timed-out")
            },
            deadlines = held,
        )
        try {
            runBlocking {
                val waiting = async { invoke(coord) }
                entered.await()
                held.pass()
                waiting.await().error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
                gate.complete(Unit)
                coord.join()
            }
            assertRecorded(fatals, events, OutOfMemoryError::class.java)
        } finally {
            coord.close()
        }
    }

    private suspend fun verifyCancelledRouterError(
        error: () -> Throwable,
        invoke: suspend (WaitCoordinator) -> Unit,
        fatals: NodeFatals,
    ) {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val coord = coordinator(
            fatals,
            router = CommandRouter { _, _, _, _ ->
                entered.complete(Unit)
                gate.await()
                throw error()
            },
        )
        try {
            runBlocking {
                val waiter = launch { invoke(coord) }
                entered.await()
                waiter.cancelAndJoin()
                gate.complete(Unit)
                coord.join()
            }
        } finally {
            coord.close()
        }
    }

    @Test
    fun `COMMITTED-only wait records fatal error when active, timed out, cancelled, or pre-cancelled`(): Unit =
        runBlocking {
            verifyActiveRouterFatal { it.execute(order, place("o-1", wait = committedOneMin)) }
            verifyTimedOutRouterFatal { it.execute(order, place("o-2", wait = committedOneMin)) }

            val (cancelledFatals, cancelledEvents) = fatals()
            verifyCancelledRouterError(
                { OutOfMemoryError("cancelled") },
                { it.execute(order, place("o-3", wait = committedOneMin)) },
                cancelledFatals,
            )
            assertRecorded(cancelledFatals, cancelledEvents, OutOfMemoryError::class.java)

            // Stored-before-await: synchronous router cancels waiter and throws before await registers.
            val (preFatals, preEvents) = fatals()
            val inlineDispatcher = JavaExecutor { it.run() }.asCoroutineDispatcher()
            var waiterJob: Job? = null
            val coord = coordinator(
                preFatals,
                router = CommandRouter { _, _, _, _ ->
                    checkNotNull(waiterJob).cancel()
                    throw OutOfMemoryError("stored-before-await")
                },
                executionContext = inlineDispatcher + preFatals.contextOf(Component.EXECUTOR, "shop"),
            )
            try {
                var rethrown: OutOfMemoryError? = null
                waiterJob = launch {
                    try {
                        coord.execute(order, place("o-4", wait = committedOneMin))
                    } catch (error: OutOfMemoryError) {
                        rethrown = error
                    }
                }
                waiterJob.join()
                coord.join()
                rethrown?.message.assert().isEqualTo("stored-before-await")
                assertRecorded(preFatals, preEvents, OutOfMemoryError::class.java)
            } finally {
                coord.close()
            }
        }

    @Test
    fun `settle records fatal error via executions async when waiter is active, timed out, or cancelled`(): Unit =
        runBlocking {
            verifyActiveRouterFatal { it.execute(order, place("s-1", wait = multiHop)) }
            verifyTimedOutRouterFatal { it.execute(order, place("s-2", wait = multiHop)) }

            val (fatals, events) = fatals()
            verifyCancelledRouterError(
                { OutOfMemoryError("cancelled") },
                { it.execute(order, place("s-3", wait = multiHop)) },
                fatals,
            )
            assertRecorded(fatals, events, OutOfMemoryError::class.java)
        }

    @Test
    fun `InheritedWaits call records fatal error when caller is active, timed out, or cancelled`(): Unit = runBlocking {
        verifyActiveRouterFatal { it.call(order, place("c-1", wait = committedOneMin), null) }
        verifyTimedOutRouterFatal { it.call(order, place("c-2", wait = committedOneMin), null) }

        val (fatals, events) = fatals()
        verifyCancelledRouterError(
            { OutOfMemoryError("call-cancelled") },
            { it.call(order, place("c-3", wait = committedOneMin), null) },
            fatals,
        )
        assertRecorded(fatals, events, OutOfMemoryError::class.java)
    }

    @Test
    fun `RelayedSends records fatal error when waiter is active or timed out`(): Unit = runBlocking {
        val (activeFatals, activeEvents) = fatals()
        val activeCoord = coordinator(activeFatals)
        val activeCmd = place("r-1", wait = committedOneMin)
        try {
            assertThrows<OutOfMemoryError> {
                activeCoord.executeRelayed(
                    activeCmd,
                    commandFunction(order, activeCmd),
                    relay { _, _ -> throw OutOfMemoryError("r-1") },
                )
            }
            activeCoord.join()
            assertRecorded(activeFatals, activeEvents, OutOfMemoryError::class.java)
        } finally {
            activeCoord.close()
        }

        val (timeoutFatals, timeoutEvents) = fatals()
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val timeoutCoord = coordinator(timeoutFatals)
        val timeoutCmd = place("r-2", wait = WaitPlan.COMMITTED.within(50.milliseconds))
        try {
            val result = timeoutCoord.executeRelayed(
                timeoutCmd,
                commandFunction(order, timeoutCmd),
                relay { _, _ ->
                    entered.complete(Unit)
                    gate.await()
                    throw OutOfMemoryError("r-2")
                },
            )
            result.status.assert().isEqualTo(CommandResult.Status.FAILED)
            result.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
            entered.await()
            gate.complete(Unit)
            timeoutCoord.join()
            assertRecorded(timeoutFatals, timeoutEvents, OutOfMemoryError::class.java)
        } finally {
            timeoutCoord.close()
        }
    }

    @Test
    fun `RelayedSends records fatal error when waiter is cancelled`(): Unit = runBlocking {
        val (fatals, events) = fatals()
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val coord = coordinator(fatals)
        val cmd = place("r-3", wait = committedOneMin)
        try {
            val waiter = launch {
                coord.executeRelayed(
                    cmd,
                    commandFunction(order, cmd),
                    relay { _, _ ->
                        entered.complete(Unit)
                        gate.await()
                        throw OutOfMemoryError("r-3")
                    },
                )
            }
            entered.await()
            waiter.cancelAndJoin()
            gate.complete(Unit)
            coord.join()
            assertRecorded(fatals, events, OutOfMemoryError::class.java)
        } finally {
            coord.close()
        }
    }

    @Test
    fun `StackOverflowError is not fatal and late settle or call logs a warning`(): Unit = runBlocking {
        val (fatals, events) = fatals()
        val logger = LoggerFactory.getLogger(WaitCoordinator::class.java.name) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            verifyCancelledRouterError(
                { StackOverflowError("committed-so") },
                { it.execute(order, place("so-1", wait = committedOneMin)) },
                fatals,
            )
            verifyCancelledRouterError(
                { StackOverflowError("settle-so") },
                { it.execute(order, place("so-2", wait = multiHop)) },
                fatals,
            )
            verifyCancelledRouterError(
                { StackOverflowError("call-so") },
                { it.call(order, place("so-3", wait = committedOneMin), null) },
                fatals,
            )
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val coord = coordinator(fatals)
            val cmd = place("so-4", wait = committedOneMin)
            try {
                val waiter = launch {
                    coord.executeRelayed(
                        cmd,
                        commandFunction(order, cmd),
                        relay { _, _ ->
                            entered.complete(Unit)
                            gate.await()
                            throw StackOverflowError("relay-so")
                        },
                    )
                }
                entered.await()
                waiter.cancelAndJoin()
                gate.complete(Unit)
                coord.join()
            } finally {
                coord.close()
            }
            fatals.isFatal.assert().isFalse()
            events.assert().isEmpty()
            val warns = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
            warns.any { "so-1" in it }.assert().describedAs("warns=$warns").isTrue()
            warns.any { "so-2" in it }.assert().describedAs("warns=$warns").isTrue()
            warns.any { "so-3" in it }.assert().describedAs("warns=$warns").isTrue()
        } finally {
            logger.detachAppender(appender)
        }
    }
}
