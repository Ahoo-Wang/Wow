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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Registering an `afterAppend` hook from inside `afterAppend`, or an `onAppendFailure` hook from inside
 * `onAppendFailure`, must neither throw `ConcurrentModificationException` nor silently drop the nested hook (#11164).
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
        val model = modelWith(
            onOpen = { cmd ->
                afterAppend {
                    trail += "after"
                    onAppendFailure { trail += "never-comp" }
                }
                Decision.events(Opened(cmd.by))
            },
            onAct = {
                onAppendFailure {
                    trail += "comp"
                    afterAppend { trail += "never-after" }
                }
                Decision.reject("nope", "rejected")
            },
        )
        val ref = model.type.ref("t", "c-cross")
        Kernel(log).execute(model, command(ref, Open("me")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        Kernel(log).execute(model, command(ref, Act(1)))
            .assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        trail.assert().containsExactly("after", "comp")
    }
}
