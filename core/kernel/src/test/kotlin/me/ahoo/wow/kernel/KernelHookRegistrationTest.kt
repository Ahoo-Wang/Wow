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

package me.ahoo.wow.kernel

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.minutes

/**
 * Registering an `afterAppend` hook from inside `afterAppend`, or an `onAppendFailure` hook from inside
 * `onAppendFailure`, must neither throw `ConcurrentModificationException` nor silently drop the nested hook (#11164).
 * What a hook asks of the attempt that settled before it ran, a key or a schedule, fails with [Misuse.State]: its
 * commit is made, or never will be, so the call would be dropped without a word (#11196).
 */
class KernelHookRegistrationTest {
    data class Open(val by: String)
    data class Act(val step: Int = 1)
    data class Opened(val by: String)
    data class Acted(val step: Int)

    class Counter(val id: String) {
        var total = 0
    }

    /** Non-copyable exception so kotlinx.coroutines stack-trace recovery preserves identity in tests. */
    private class ExactCause(val code: Int, message: String) : RuntimeException(message)

    private class MapStates : StateCache {
        private val states = HashMap<AggregateRef, CachedState>()
        override fun take(ref: AggregateRef): CachedState? = states.remove(ref)
        override fun put(ref: AggregateRef, state: CachedState) {
            states[ref] = state
        }
    }

    private val trail = CopyOnWriteArrayList<String>()
    private var sequence = 0

    private fun command(ref: AggregateRef, body: Any) =
        Command("c-${++sequence}", "r-$sequence", ref, body)

    private fun modelWith(
        onOpen: suspend DecideScope.(Open) -> Decision = { Decision.events(Opened(it.by)) },
        onAct: suspend DecideScope.(Act) -> Decision = { Decision.events(Acted(it.step)) },
    ) = aggregate<Counter>("test", "counter") {
        initial { Counter(it.id) }
        decideSuspending<Open>(Creation.REQUIRED) { _, cmd -> onOpen(cmd) }
        decideSuspending<Act> { _, cmd -> onAct(cmd) }
        evolve<Opened> { }
        evolve<Acted> { total += it.step }
    }

    @Test
    fun `an afterAppend hook registering another runs them in FIFO order and returns Committed`(): Unit = runBlocking {
        val model = modelWith(
            onOpen = { cmd ->
                afterAppend {
                    trail += "H1"
                    afterAppend { trail += "H3" }
                }
                afterAppend { trail += "H2" }
                Decision.events(Opened(cmd.by))
            },
        )
        val log = InMemoryEventLog()
        val ref = model.type.ref("t", "c-1")
        val outcome = Kernel(log).execute(model, command(ref, Open("me")))
        outcome.assert().isInstanceOf(CommandOutcome.Committed::class.java)
        trail.assert().containsExactly("H1", "H2", "H3")
        log.read(ref).toList().map { it.version }.assert().containsExactly(1)
    }

    @Test
    fun `a compensation registering another runs LIFO before earlier compensations and preserves the cause`(): Unit =
        runBlocking {
            val model = modelWith(
                onOpen = {
                    onAppendFailure { trail += "A" }
                    onAppendFailure {
                        trail += "B"
                        onAppendFailure { trail += "C" }
                    }
                    throw UnsupportedOperationException("decide failed")
                },
            )
            val ref = model.type.ref("t", "c-2")
            val failure = runCatching { Kernel(InMemoryEventLog()).execute(model, command(ref, Open("me"))) }
                .exceptionOrNull()
            failure.assert().isInstanceOf(UnsupportedOperationException::class.java)
            failure!!.message.assert().isEqualTo("decide failed")
            failure.suppressed.assert().isEmpty()
            trail.assert().containsExactly("B", "C", "A")
        }

    @Test
    fun `a single compensation registering another still runs the nested compensation`(): Unit = runBlocking {
        val model = modelWith(
            onOpen = {
                onAppendFailure {
                    trail += "only"
                    onAppendFailure { trail += "nested" }
                }
                Decision.reject("nope", "rejected")
            },
        )
        val ref = model.type.ref("t", "c-3")
        val outcome = Kernel(InMemoryEventLog()).execute(model, command(ref, Open("me")))
        outcome.assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        trail.assert().containsExactly("only", "nested")
    }

    @Test
    fun `nested afterAppend hooks still run when their parent throws a normal or fatal failure`(): Unit = runBlocking {
        val normalModel = modelWith(
            onOpen = { cmd ->
                afterAppend {
                    trail += "H1"
                    afterAppend { trail += "H3" }
                    throw IllegalStateException("H1 failed")
                }
                afterAppend { trail += "H2" }
                Decision.events(Opened(cmd.by))
            },
        )
        val log = InMemoryEventLog()
        val ref1 = normalModel.type.ref("t", "c-4")
        Kernel(log).execute(normalModel, command(ref1, Open("me")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        trail.assert().containsExactly("H1", "H2", "H3")

        trail.clear()
        val oom = OutOfMemoryError("afterAppend oom")
        val fatalModel = modelWith(
            onOpen = { cmd ->
                afterAppend {
                    trail += "F1"
                    afterAppend { trail += "F3" }
                    throw oom
                }
                afterAppend { trail += "F2" }
                Decision.events(Opened(cmd.by))
            },
        )
        val ref2 = fatalModel.type.ref("t", "c-5")
        val thrown = runCatching { Kernel(log).execute(fatalModel, command(ref2, Open("me"))) }.exceptionOrNull()
        thrown.assert().isSameAs(oom)
        trail.assert().containsExactly("F1", "F2", "F3")
    }

    @Test
    fun `nested compensations still run on normal failure, self-rethrown cause, and fatal error`(): Unit = runBlocking {
        val cause = ExactCause(1, "root failure")
        val secondFail = IllegalStateException("nested failed")
        val normalModel = aggregate<Counter>("test", "counter") {
            initial { Counter(it.id) }
            decide<Open>(Creation.REQUIRED) { _, _ ->
                onAppendFailure { trail += "A" }
                onAppendFailure {
                    trail += "B"
                    onAppendFailure {
                        trail += "C"
                        throw secondFail
                    }
                    // Rethrowing the exact decision cause still lets remaining compensations run without self-suppression.
                    throw cause
                }
                throw cause
            }
            evolve<Opened> { }
        }
        val log = InMemoryEventLog()
        val thrown = runCatching {
            Kernel(log).execute(normalModel, command(normalModel.type.ref("t", "c-6"), Open("me")))
        }.exceptionOrNull()
        thrown.assert().isSameAs(cause)
        thrown!!.suppressed.toList().assert().containsExactly(secondFail)
        trail.assert().containsExactly("B", "C", "A")

        trail.clear()
        val oom = OutOfMemoryError("undo oom")
        val nonFatal = IllegalStateException("earlier undo failed")
        val fatalCause = ExactCause(2, "root before oom")
        val fatalModel = aggregate<Counter>("test", "counter") {
            initial { Counter(it.id) }
            decide<Open>(Creation.REQUIRED) { _, _ ->
                onAppendFailure {
                    trail += "A"
                    throw nonFatal
                }
                onAppendFailure {
                    trail += "B"
                    onAppendFailure { trail += "C" }
                    throw oom
                }
                throw fatalCause
            }
            evolve<Opened> { }
        }
        val fatalThrown = runCatching {
            Kernel(log).execute(fatalModel, command(fatalModel.type.ref("t", "c-7"), Open("me")))
        }.exceptionOrNull()
        fatalThrown.assert().isSameAs(oom)
        fatalThrown!!.suppressed.toList().assert().containsExactly(fatalCause)
        fatalCause.suppressed.toList().assert().containsExactly(nonFatal)
        trail.assert().containsExactly("B", "C", "A")
    }

    private fun syncBatchModel(
        onAct: DecideScope.(Act) -> Decision,
    ) = aggregate<Counter>("test", "counter") {
        initial { Counter(it.id) }
        decide<Open>(Creation.REQUIRED) { _, cmd -> Decision.events(Opened(cmd.by)) }
        decide<Act> { _, cmd -> onAct(cmd) }
        evolve<Opened> { }
        evolve<Acted> { total += it.step }
    }

    @Test
    fun `a batch member registering a nested afterAppend commits every member cleanly`(): Unit = runBlocking {
        val model = syncBatchModel { cmd ->
            if (cmd.step == 2) {
                afterAppend {
                    trail += "B1"
                    afterAppend { trail += "B3" }
                }
                afterAppend { trail += "B2" }
            }
            Decision.events(Acted(cmd.step))
        }
        val log = InMemoryEventLog()
        val ref = model.type.ref("t", "c-batch-after")
        Kernel(log).execute(model, command(ref, Open("me")))
        val outcomes = Kernel(log).executeBatch(
            model,
            listOf(QueuedCommand(command(ref, Act(1))), QueuedCommand(command(ref, Act(2)))),
        )
        outcomes.forEach { it.assert().isInstanceOf(BatchOutcome.Done::class.java) }
        trail.assert().containsExactly("B1", "B2", "B3")
    }

    @Test
    fun `a batch member registering a nested compensation runs it without corrupting outcomes or cached state`(): Unit =
        runBlocking {
            val model = syncBatchModel { cmd ->
                when (cmd.step) {
                    1 -> Decision.events(Acted(10))
                    2 -> {
                        onAppendFailure { trail += "m2-A" }
                        onAppendFailure {
                            trail += "m2-B"
                            onAppendFailure { trail += "m2-C" }
                        }
                        Decision.events(Acted(20))
                    }
                    else -> {
                        onAppendFailure { trail += "m3-A" }
                        onAppendFailure {
                            trail += "m3-B"
                            onAppendFailure { trail += "m3-C" }
                        }
                        Decision.events(Acted(30))
                    }
                }
            }
            val base = InMemoryEventLog()
            val states = MapStates()
            val ref = model.type.ref("t", "c-batch-comp")
            Kernel(base, states = states).execute(model, command(ref, Open("me")))
            val partialReject = object : EventLog by base {
                override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                    val first = base.append(streams[0].stream, streams[0].transport)
                    return listOf(
                        first,
                        AppendOutcome.Rejected(IllegalStateException("member 2 rejected")),
                        AppendOutcome.Conflict(2),
                    )
                }
            }
            val batchKernel = Kernel(partialReject, states = states)
            val outcomes = batchKernel.executeBatch(
                model,
                listOf(
                    QueuedCommand(command(ref, Act(1))),
                    QueuedCommand(command(ref, Act(2))),
                    QueuedCommand(command(ref, Act(3))),
                ),
            )
            outcomes[0].assert().isInstanceOf(BatchOutcome.Done::class.java)
            outcomes[1].assert().isInstanceOf(BatchOutcome.Failed::class.java)
            outcomes[2].assert().isSameAs(BatchOutcome.Again)
            trail.assert().containsExactly("m2-B", "m2-C", "m2-A", "m3-B", "m3-C", "m3-A")
            // Cached state reflects only the committed member (total == 10), not the uncommitted members.
            var seenTotal = -1
            val checkModel = aggregate<Counter>("test", "counter") {
                initial { Counter(it.id) }
                decide<Open>(Creation.REQUIRED) { _, cmd -> Decision.events(Opened(cmd.by)) }
                decide<Act> { state, cmd ->
                    seenTotal = state.total
                    Decision.events(Acted(cmd.step))
                }
                evolve<Opened> { }
                evolve<Acted> { total += it.step }
            }
            batchKernel.execute(checkModel, command(ref, Act(1)))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            seenTotal.assert().isEqualTo(10)
        }

    @Test
    fun `reserve and release inside running afterAppend or compensate hooks fail with Misuse State without mutating store`(): Unit =
        runBlocking {
            val reservations = InMemoryReservationStore()
            val log = InMemoryEventLog()
            val kernel = Kernel(log, reservations = reservations)
            var releaseError: Throwable? = null
            var reserveError: Throwable? = null
            val model = modelWith(
                onOpen = { cmd ->
                    reserve("email", "alice@example.com").assert().isTrue()
                    afterAppend {
                        releaseError = runCatching { release("email", "alice@example.com") }.exceptionOrNull()
                        reserveError = runCatching { reserve("email", "bob@example.com") }.exceptionOrNull()
                    }
                    Decision.events(Opened(cmd.by))
                },
                onAct = {
                    onAppendFailure { release("email", "alice@example.com") }
                    onAppendFailure { reserve("email", "charlie@example.com") }
                    throw UnsupportedOperationException("fail after opening")
                },
            )
            val ref1 = model.type.ref("t", "c-res-1")
            kernel.execute(model, command(ref1, Open("me")))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            releaseError.assert().isInstanceOf(Misuse.State::class.java)
            reserveError.assert().isInstanceOf(Misuse.State::class.java)

            // Neither alice's key was released nor bob's key was reserved by the afterAppend hook.
            var aliceTaken = false
            var bobTaken = false
            val probeModel = modelWith(
                onOpen = { cmd ->
                    aliceTaken = reserve("email", "alice@example.com")
                    bobTaken = reserve("email", "bob@example.com")
                    Decision.events(Opened(cmd.by))
                },
            )
            val ref2 = model.type.ref("t", "c-res-2")
            kernel.execute(probeModel, command(ref2, Open("other")))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            aliceTaken.assert().isFalse()
            bobTaken.assert().isTrue()

            // Calling reserve or release inside a compensation hook also fails with Misuse.State (suppressed on cause).
            val compFailure = runCatching { kernel.execute(model, command(ref1, Act(1))) }.exceptionOrNull()
            compFailure.assert().isInstanceOf(UnsupportedOperationException::class.java)
            compFailure!!.suppressed.toList().assert().hasSize(2)
            compFailure.suppressed.forEach { it.assert().isInstanceOf(Misuse.State::class.java) }
        }

    @Test
    fun `cross-registering the opposite hook kind from a settled hook does not run it`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        var afterCrossError: Throwable? = null
        var compCrossError: Throwable? = null
        val model = modelWith(
            onOpen = { cmd ->
                afterAppend {
                    trail += "after"
                    afterCrossError = runCatching { onAppendFailure { trail += "never-comp" } }.exceptionOrNull()
                    trail += "after-cont"
                }
                Decision.events(Opened(cmd.by))
            },
            onAct = {
                onAppendFailure {
                    trail += "comp"
                    compCrossError = runCatching { afterAppend { trail += "never-after" } }.exceptionOrNull()
                    trail += "comp-cont"
                }
                Decision.reject("nope", "rejected")
            },
        )
        val ref = model.type.ref("t", "c-cross")
        Kernel(log).execute(model, command(ref, Open("me")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        Kernel(log).execute(model, command(ref, Act(1)))
            .assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        afterCrossError.assert().isNull()
        compCrossError.assert().isNull()
        trail.assert().containsExactly("after", "after-cont", "comp", "comp-cont")
    }

    private val soon = ScheduleRule.after(30.minutes)

    /** Every way a hook may schedule or cancel, on a key the decision scheduled ("kept") and on one it did not. */
    private val lateCalls: List<DecideScope.() -> Unit> = listOf(
        { schedule("late", soon, Act(2)) },
        { schedule("late", soon, Act(2), command.ref.type.ref("t", "other")) },
        { schedule("kept", ScheduleRule.after(1.minutes), Act(3)) },
        { cancelSchedule("kept") },
    )

    /** Calls whose arguments the scope refuses while the command is decided. */
    private val invalidCalls: List<DecideScope.() -> Unit> = listOf(
        { schedule(" ", soon, Act(2)) },
        { schedule("late", ScheduleRule.cron("nonsense"), Act(2)) },
        { schedule("late", soon, "no command of the model") },
        { cancelSchedule(" ") },
    )

    /** What each of [calls] fails with on this scope; null for one that does not. */
    private fun DecideScope.failuresOf(calls: List<DecideScope.() -> Unit>): List<Throwable?> =
        calls.map { call -> runCatching { call() }.exceptionOrNull() }

    /** Each of the [calls] made once the attempt had settled failed with [Misuse.State]. */
    private fun List<Throwable?>.assertSettled(calls: List<DecideScope.() -> Unit>, on: String = "a settled attempt") {
        assert().describedAs(on).hasSize(calls.size)
        forEach { it.assert().describedAs(on).isInstanceOf(Misuse.State::class.java) }
    }

    private suspend fun EventLog.eventNames(ref: AggregateRef): List<List<String>> =
        read(ref).toList().map { stream -> stream.events.map { it.name } }

    @Test
    fun `schedule and cancelSchedule inside a running afterAppend hook fail with Misuse State and leave the commit as it was`(): Unit =
        runBlocking {
            lateinit var scope: AttemptScope
            var decided = emptyList<Any>()
            var failures = emptyList<Throwable?>()
            val model = modelWith(
                onOpen = { cmd ->
                    schedule("kept", soon, Act(1))
                    scope = this as AttemptScope
                    decided = scope.scheduleEvents()
                    afterAppend { failures = failuresOf(lateCalls) }
                    Decision.events(Opened(cmd.by))
                },
                onAct = { cmd ->
                    cancelSchedule("kept")
                    Decision.events(Acted(cmd.step))
                },
            )
            val log = InMemoryEventLog()
            val ref = model.type.ref("t", "c-late-after")
            val committed = Kernel(log).execute(model, command(ref, Open("me"))) as CommandOutcome.Committed
            decided.assert().hasSize(1)
            scope.scheduleEvents().assert().isEqualTo(decided)
            failures.assertSettled(lateCalls)
            committed.schedules.assert().isEqualTo(mapOf("kept" to soon))
            log.eventNames(ref).assert().containsExactly(listOf("test.counter.Opened", Schedules.SCHEDULE_SET))

            // The schedule stands, and the next command, an attempt of its own, cancels it.
            Kernel(log).execute(model, command(ref, Act(1))).assert().isInstanceOf(CommandOutcome.Committed::class.java)
            log.eventNames(ref).last().assert().containsExactly("test.counter.Acted", Schedules.SCHEDULE_CANCELLED)
        }

    @Test
    fun `a hook that schedules too late is logged and fails neither the commit nor the hooks after it`(): Unit =
        runBlocking {
            val model = modelWith(
                onOpen = { cmd ->
                    lateCalls.forEach { call ->
                        afterAppend {
                            call()
                            trail += "unreached"
                        }
                    }
                    afterAppend { trail += "next" }
                    Decision.events(Opened(cmd.by))
                },
                onAct = {
                    onAppendFailure { trail += "first registered" }
                    lateCalls.forEach { call ->
                        onAppendFailure {
                            call()
                            trail += "unreached"
                        }
                    }
                    Decision.reject("nope", "rejected")
                },
            )
            val log = InMemoryEventLog()
            val ref = model.type.ref("t", "c-late-logged")
            val afterFailures = loggedFailures {
                Kernel(log).execute(model, command(ref, Open("me")))
                    .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            }
            trail.assert().containsExactly("next")
            // A rejection has no cause that a compensation's failure could join.
            val compensationFailures = loggedFailures {
                Kernel(log).execute(model, command(ref, Act(1)))
                    .assert().isInstanceOf(CommandOutcome.Rejected::class.java)
            }
            trail.assert().containsExactly("next", "first registered")
            val misuses = List(lateCalls.size) { Misuse.State::class.java.name }
            afterFailures.assert().isEqualTo(misuses)
            compensationFailures.assert().isEqualTo(misuses)
            log.eventNames(ref).assert().containsExactly(listOf("test.counter.Opened"))
        }

    /** The class of each failure the kernel logs while [block] runs, in order. */
    private suspend fun loggedFailures(block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(Kernel::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.mapNotNull { it.throwableProxy?.className }
    }

    @Test
    fun `schedule and cancelSchedule inside a compensation of a failed decision join its cause as Misuse State`(): Unit =
        runBlocking {
            lateinit var scope: AttemptScope
            var decided = emptyList<Any>()
            val model = modelWith(
                onOpen = {
                    schedule("kept", soon, Act(1))
                    scope = this as AttemptScope
                    decided = scope.scheduleEvents()
                    lateCalls.forEach { call -> onAppendFailure { call() } }
                    throw UnsupportedOperationException("decide failed")
                },
            )
            val log = InMemoryEventLog()
            val ref = model.type.ref("t", "c-late-thrown")
            val failure = runCatching { Kernel(log).execute(model, command(ref, Open("me"))) }.exceptionOrNull()
            failure.assert().isInstanceOf(UnsupportedOperationException::class.java)
            decided.assert().hasSize(1)
            scope.scheduleEvents().assert().isEqualTo(decided)
            failure!!.suppressed.toList().assertSettled(lateCalls)
            log.eventNames(ref).assert().isEmpty()
        }

    /** An attempt that ends compensated: what it decides, scheduling "kept" or not, and what the log answers it. */
    private class Ending(
        val name: String,
        val decision: Decision,
        val schedules: Boolean = true,
        val appended: AppendOutcome? = null,
    )

    @Test
    fun `schedule and cancelSchedule inside a compensation fail with Misuse State whatever ended the attempt`(): Unit =
        runBlocking {
            val opened = Decision.events(Opened("me"))
            val endings = listOf(
                Ending("a rejection", Decision.reject("nope", "rejected")),
                Ending("a rejection that commits events", Decision.reject("nope", "rejected", listOf(Opened("no")))),
                Ending("a decision of nothing", Decision.NoOp, schedules = false),
                Ending("a refused append", opened, appended = AppendOutcome.Rejected(ExactCause(3, "refused"))),
                Ending("an unwritable append", opened, appended = AppendOutcome.Unwritable(ExactCause(4, "down"))),
                Ending("a voided request", opened, appended = AppendOutcome.Voided.of(null)),
            )
            endings.forEachIndexed { at, ending ->
                lateinit var scope: AttemptScope
                var decided = emptyList<Any>()
                var failures = emptyList<Throwable?>()
                val model = modelWith(
                    onOpen = {
                        if (ending.schedules) schedule("kept", soon, Act(1))
                        scope = this as AttemptScope
                        decided = scope.scheduleEvents()
                        onAppendFailure { failures = failuresOf(lateCalls) }
                        ending.decision
                    },
                )
                val base = InMemoryEventLog()
                val log = object : EventLog by base {
                    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                        ending.appended ?: base.append(stream, transport)
                }
                val ref = model.type.ref("t", "c-late-ending-$at")
                runCatching { Kernel(log).execute(model, command(ref, Open("me"))) }
                scope.scheduleEvents().assert().describedAs(ending.name).isEqualTo(decided)
                failures.assertSettled(lateCalls, ending.name)
                base.eventNames(ref).flatten().assert().describedAs(ending.name)
                    .doesNotContain(Schedules.SCHEDULE_SET, Schedules.SCHEDULE_CANCELLED)
            }
        }

    @Test
    fun `a conflicting attempt refuses its compensation's schedules and the next attempt commits its own`(): Unit =
        runBlocking {
            val failures = ArrayList<List<Throwable?>>()
            var attempts = 0
            val model = modelWith(
                onAct = { cmd ->
                    attempts++
                    schedule("attempt-$attempts", soon, Act(1))
                    onAppendFailure { failures += failuresOf(lateCalls) }
                    Decision.events(Acted(cmd.step))
                },
            )
            val base = InMemoryEventLog()
            val ref = model.type.ref("t", "c-late-conflict")
            Kernel(base).execute(model, command(ref, Open("me")))
            val conflictingOnce = object : EventLog by base {
                override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                    if (attempts == 1) AppendOutcome.Conflict(1) else base.append(stream, transport)
            }
            val committed =
                Kernel(conflictingOnce).execute(model, command(ref, Act(1))) as CommandOutcome.Committed
            attempts.assert().isEqualTo(2)
            failures.single().assertSettled(lateCalls)
            committed.schedules.assert().isEqualTo(mapOf("attempt-2" to soon))
            base.eventNames(ref).last().assert().containsExactly("test.counter.Acted", Schedules.SCHEDULE_SET)
        }

    @Test
    fun `a settled attempt answers Misuse State before it looks at the arguments of schedule and cancelSchedule`(): Unit =
        runBlocking {
            var deciding = emptyList<Throwable?>()
            var after = emptyList<Throwable?>()
            var compensating = emptyList<Throwable?>()
            val model = modelWith(
                onOpen = { cmd ->
                    deciding = failuresOf(invalidCalls)
                    afterAppend { after = failuresOf(invalidCalls) }
                    Decision.events(Opened(cmd.by))
                },
                onAct = {
                    onAppendFailure { compensating = failuresOf(invalidCalls) }
                    Decision.reject("nope", "rejected")
                },
            )
            val log = InMemoryEventLog()
            val ref = model.type.ref("t", "c-late-invalid")
            Kernel(log).execute(model, command(ref, Open("me")))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            Kernel(log).execute(model, command(ref, Act(1)))
                .assert().isInstanceOf(CommandOutcome.Rejected::class.java)
            // The control: while the command is decided, each call is refused for its arguments.
            deciding.assert().hasSize(invalidCalls.size)
            deciding.forEach { it.assert().isInstanceOf(Misuse.Argument::class.java) }
            after.assertSettled(invalidCalls)
            compensating.assertSettled(invalidCalls)
        }

    @Test
    fun `schedule and cancelSchedule inside a nested hook fail with Misuse State`(): Unit = runBlocking {
        var after = emptyList<Throwable?>()
        var compensating = emptyList<Throwable?>()
        val model = modelWith(
            onOpen = { cmd ->
                afterAppend { afterAppend { after = failuresOf(lateCalls) } }
                Decision.events(Opened(cmd.by))
            },
            onAct = {
                onAppendFailure { onAppendFailure { compensating = failuresOf(lateCalls) } }
                Decision.reject("nope", "rejected")
            },
        )
        val log = InMemoryEventLog()
        val ref = model.type.ref("t", "c-late-nested")
        Kernel(log).execute(model, command(ref, Open("me")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        Kernel(log).execute(model, command(ref, Act(1)))
            .assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        after.assertSettled(lateCalls)
        compensating.assertSettled(lateCalls)
        log.eventNames(ref).assert().containsExactly(listOf("test.counter.Opened"))
    }

    @Test
    fun `the hooks of a batch's members fail with Misuse State when they schedule or cancel`(): Unit = runBlocking {
        val failures = LinkedHashMap<String, List<Throwable?>>()
        val model = syncBatchModel { cmd ->
            schedule("step-${cmd.step}", soon, Act(1))
            onAppendFailure { failures["undo ${cmd.step}"] = failuresOf(lateCalls) }
            // Only the last member of a batch may read its state after the append: this action ends the batch.
            if (cmd.step == 2) afterAppend { failures["after 2"] = failuresOf(lateCalls) }
            check(cmd.step != 5) { "The decision failed." }
            Decision.events(Acted(cmd.step))
        }
        val base = InMemoryEventLog()
        val ref = model.type.ref("t", "c-late-batch")
        Kernel(base).execute(model, command(ref, Open("me")))
        var refusing = false
        val batches = ArrayList<Int>()
        val log = object : EventLog by base {
            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                batches += streams.size
                return if (refusing) {
                    listOf(AppendOutcome.Rejected(ExactCause(5, "member 3 refused")), AppendOutcome.Conflict(3))
                } else {
                    base.appendAll(streams)
                }
            }
        }
        suspend fun batch(vararg steps: Int) =
            Kernel(log).executeBatch(model, steps.map { QueuedCommand(command(ref, Act(it))) })

        batch(1, 2).forEach { it.assert().isInstanceOf(BatchOutcome.Done::class.java) }
        failures.keys.assert().containsExactly("after 2")
        val committed = listOf("test.counter.Acted", Schedules.SCHEDULE_SET)
        base.eventNames(ref).drop(1).assert().containsExactly(committed, committed)

        // The first member's stream is refused, the one behind it is handed back.
        refusing = true
        val refused = batch(3, 4)
        refused[0].assert().isInstanceOf(BatchOutcome.Failed::class.java)
        refused[1].assert().isSameAs(BatchOutcome.Again)
        failures.keys.assert().containsExactly("after 2", "undo 3", "undo 4")

        // A member that fails deciding ends the batch before it.
        refusing = false
        batch(6, 5)[1].assert().isSameAs(BatchOutcome.Again)
        failures.keys.assert().containsExactly("after 2", "undo 3", "undo 4", "undo 5")

        batches.assert().containsExactly(2, 2, 1)
        failures.forEach { (hook, met) -> met.assertSettled(lateCalls, hook) }
        base.eventNames(ref).drop(1).assert().containsExactly(committed, committed, committed)
    }
}
