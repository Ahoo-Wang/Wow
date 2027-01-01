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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies #11263: once an attempt's hook drain finishes (or the attempt closes without running hooks), late calls to
 * `onAppendFailure`, `afterAppend`, and `putResult` fail fast with [Misuse.State] rather than being silently dropped,
 * closing happens atomically with observing an empty hook queue, and calls during append / running hooks keep working.
 */
class KernelLateHookTest {
    class Counter {
        var total = 0
    }

    data class Run(val tag: String, val delta: Int = 1)
    data class Pure(val delta: Int = 1)
    data class Ran(val tag: String, val delta: Int = 1)

    private class MapStates : StateCache {
        private val cache = ConcurrentHashMap<AggregateRef, CachedState>()
        override fun take(ref: AggregateRef): CachedState? = cache.remove(ref)
        override fun put(ref: AggregateRef, state: CachedState) {
            cache[ref] = state
        }
    }

    private var seq = 0

    private fun command(ref: AggregateRef, body: Any, requestId: String = "req-${++seq}"): Command<Any> =
        Command("cmd-$seq", requestId, ref, body)

    private fun modelWith(
        onRun: suspend DecideScope.(Counter, Run) -> Decision = { _, c -> Decision.events(Ran(c.tag, c.delta)) },
        onPure: DecideScope.(Counter, Pure) -> Decision = { _, c -> Decision.events(Ran("p", c.delta)) },
    ) = aggregate<Counter>("test", "counter") {
        initial { Counter() }
        decideSuspending<Run>(Creation.ALLOWED) { state, cmd -> onRun(state, cmd) }
        decide<Pure>(Creation.ALLOWED) { state, cmd -> onPure(state, cmd) }
        evolve<Ran> { total += it.delta }
    }

    private fun assertAllLateClosed(scope: DecideScope, label: String) {
        var ranComp = false
        var ranAfter = false
        val failures = listOf(
            "onAppendFailure" to runCatching { scope.onAppendFailure { ranComp = true } }.exceptionOrNull(),
            "afterAppend" to runCatching { scope.afterAppend { ranAfter = true } }.exceptionOrNull(),
            "putResult" to runCatching { scope.putResult("late", 1) }.exceptionOrNull(),
        )
        failures.forEach { (op, failure) ->
            failure.assert().describedAs("$label -> $op").isInstanceOf(Misuse.State::class.java)
        }
        ranComp.assert().describedAs("$label comp ran").isFalse()
        ranAfter.assert().describedAs("$label after ran").isFalse()
    }

    private data class SingleEnding(
        val name: String,
        val decide: DecideScope.(Run) -> Decision = { Decision.events(Ran(it.tag)) },
        val append: (suspend (EventLog, EventStreamRecord, ByteArray?, Int) -> AppendOutcome)? = null,
        val cancelDuringAppend: Boolean = false,
    )

    @Test
    fun `late onAppendFailure afterAppend and putResult fail with Misuse State after every single ending`(): Unit =
        runBlocking {
            val endings = listOf(
                SingleEnding("commit"),
                SingleEnding("rejection", decide = { Decision.reject("nope", "refused") }),
                SingleEnding(
                    "rejection with events",
                    decide = { Decision.reject("nope", "refused", listOf(Ran("rej"))) },
                ),
                SingleEnding("NoOp", decide = { Decision.NoOp }),
                SingleEnding("decide throws", decide = { throw IllegalStateException("decide boom") }),
                SingleEnding(
                    "conflict",
                    append = { base, s, t, n -> if (n == 1) AppendOutcome.Conflict(0) else base.append(s, t) },
                ),
                SingleEnding(
                    "duplicate",
                    append = { base, s, t, _ ->
                        val prior = s.copyWith(commandId = "prior-${s.commandId}", appendId = "append-prior")
                        base.append(prior, t)
                        AppendOutcome.AlreadyCommitted(prior)
                    },
                ),
                SingleEnding("rejected", append = { _, _, _, _ -> AppendOutcome.Rejected(IOException("refused")) }),
                SingleEnding("unwritable", append = { _, _, _, _ -> AppendOutcome.Unwritable(IOException("down")) }),
                SingleEnding("voided", append = { _, _, _, _ -> AppendOutcome.Voided.of(null) }),
                SingleEnding("unknown", append = { _, _, _, _ -> AppendOutcome.Unknown(IOException("lost")) }),
                SingleEnding(
                    "fatal unwritable",
                    append = { _, _, _, _ -> AppendOutcome.Unwritable(OutOfMemoryError("fatal unwritable")) },
                ),
                SingleEnding("append throws OOM", append = { _, _, _, _ -> throw OutOfMemoryError("append oom") }),
                SingleEnding("caller cancelled", cancelDuringAppend = true),
            )
            for (seeded in listOf(false, true)) {
                for (ending in endings) {
                    verifySingleEnding(ending, seeded)
                }
            }
        }

    private suspend fun verifySingleEnding(ending: SingleEnding, seeded: Boolean) {
        val scopes = CopyOnWriteArrayList<DecideScope>()
        val model = modelWith(
            onRun = { _, cmd ->
                scopes += this
                if (seeded) {
                    onAppendFailure { }
                    afterAppend { }
                    putResult("seed", 1)
                }
                ending.decide(this, cmd)
            },
        )
        val base = InMemoryEventLog()
        val calls = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val log = object : EventLog by base {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                val n = calls.incrementAndGet()
                if (ending.cancelDuringAppend) {
                    entered.complete(Unit)
                    release.await()
                    return base.append(stream, transport)
                }
                return ending.append?.invoke(base, stream, transport, n) ?: base.append(stream, transport)
            }
        }
        val ref = model.type.ref("t", "single-${ending.name.replace(' ', '_')}-$seeded")
        if (ending.cancelDuringAppend) {
            runBlocking {
                val job = launch {
                    runCatching { Kernel(log).execute(model, command(ref, Run("go"))) }
                }
                entered.await()
                job.cancel(CancellationException("caller gone"))
                release.complete(Unit)
                job.join()
            }
        } else {
            runCatching { Kernel(log).execute(model, command(ref, Run("go"))) }
        }
        scopes.assert().describedAs("${ending.name} (seeded=$seeded)").isNotEmpty()
        scopes.forEachIndexed { idx, scope ->
            assertAllLateClosed(scope, "${ending.name} seeded=$seeded attempt#${idx + 1}")
        }
    }

    @Test
    fun `late calls fail with Misuse State across batch endings including unknown handed-back OOM cancelled and abandoned`():
        Unit = runBlocking {
        // 1. Committed + unknown + handed-back members.
        runBatchCase("committed") { base, streams -> base.appendAll(streams) }
        runBatchCase("unknown") { _, streams -> List(streams.size) { AppendOutcome.Unknown(IOException("lost")) } }
        runBatchCase("handed-back") { _, streams ->
            listOf(AppendOutcome.Rejected(IOException("first refused"))) +
                List(streams.size - 1) { AppendOutcome.Conflict(1) }
        }
        runBatchCase("appendAll OOM") { _, _ -> throw OutOfMemoryError("batch oom") }

        // 2. Caller cancelled during appendAll.
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cancelledScopes = CopyOnWriteArrayList<DecideScope>()
        val cancelModel = modelWith(onPure = { _, cmd ->
            cancelledScopes += this
            Decision.events(Ran("p", cmd.delta))
        })
        val cancelBase = InMemoryEventLog()
        val cancelLog = object : EventLog by cancelBase {
            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                entered.complete(Unit)
                release.await()
                return cancelBase.appendAll(streams)
            }
        }
        val cancelRef = cancelModel.type.ref("t", "batch-cancel")
        val cancelJob = launch {
            runCatching {
                Kernel(cancelLog, states = MapStates(), options = KernelOptions(recentRequests = 64))
                    .executeBatch(cancelModel, listOf(QueuedCommand(command(cancelRef, Pure(1)))))
            }
        }
        entered.await()
        cancelJob.cancel(CancellationException("batch caller cancelled"))
        release.complete(Unit)
        cancelJob.join()
        cancelledScopes.single().let { assertAllLateClosed(it, "batch caller cancelled") }

        // 3. Batch abandoned before append by cancellation (non-fatal) and by a fatal OOM on a later member.
        for (fatal in listOf(false, true)) {
            val abandonedScopes = CopyOnWriteArrayList<DecideScope>()
            val n = AtomicInteger()
            val abandonModel = modelWith(onPure = { _, cmd ->
                abandonedScopes += this
                if (n.incrementAndGet() == 2) {
                    if (fatal) {
                        throw OutOfMemoryError("member2 fatal")
                    } else {
                        throw CancellationException("member2 cancelled")
                    }
                }
                Decision.events(Ran("p", cmd.delta))
            })
            val ref = abandonModel.type.ref("t", "batch-abandon-$fatal")
            val kernel = Kernel(InMemoryEventLog(), states = MapStates(), options = KernelOptions(recentRequests = 64))
            runCatching {
                kernel.executeBatch(
                    abandonModel,
                    listOf(QueuedCommand(command(ref, Pure(1))), QueuedCommand(command(ref, Pure(2)))),
                )
            }
            abandonedScopes.assert().hasSize(2)
            abandonedScopes.forEachIndexed { idx, s ->
                assertAllLateClosed(s, "batch abandon fatal=$fatal member#${idx + 1}")
            }
        }
    }

    private suspend fun runBatchCase(
        label: String,
        appendAllFn: suspend (EventLog, List<Append>) -> List<AppendOutcome>,
    ) {
        val scopes = CopyOnWriteArrayList<DecideScope>()
        val model = modelWith(onPure = { _, cmd ->
            scopes += this
            Decision.events(Ran("p", cmd.delta))
        })
        val base = InMemoryEventLog()
        val log = object : EventLog by base {
            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> = appendAllFn(base, streams)
        }
        val ref = model.type.ref("t", "batch-${label.replace(' ', '_')}")
        val kernel = Kernel(log, states = MapStates(), options = KernelOptions(recentRequests = 64))
        runCatching {
            kernel.executeBatch(
                model,
                listOf(QueuedCommand(command(ref, Pure(1))), QueuedCommand(command(ref, Pure(2)))),
            )
        }
        scopes.assert().describedAs(label).hasSize(2)
        scopes.forEachIndexed { idx, scope -> assertAllLateClosed(scope, "batch $label member#${idx + 1}") }
    }

    @Test
    fun `late calls fail with Misuse State after an afterAppend or compensation hook threw a fatal error`(): Unit =
        runBlocking {
            lateinit var afterScope: DecideScope
            lateinit var compScope: DecideScope
            val model = modelWith(
                onRun = { _, cmd ->
                    if (cmd.tag == "after-fatal") {
                        afterScope = this
                        afterAppend { throw OutOfMemoryError("after fatal") }
                        Decision.events(Ran(cmd.tag))
                    } else {
                        compScope = this
                        onAppendFailure { throw OutOfMemoryError("comp fatal") }
                        Decision.reject("nope", "refused")
                    }
                },
            )
            val kernel = Kernel(InMemoryEventLog())
            runCatching {
                kernel.execute(model, command(model.type.ref("t", "hf-1"), Run("after-fatal")))
            }.exceptionOrNull().assert().isInstanceOf(OutOfMemoryError::class.java)
            assertAllLateClosed(afterScope, "afterAppend fatal")

            runCatching {
                kernel.execute(model, command(model.type.ref("t", "hf-2"), Run("comp-fatal")))
            }.exceptionOrNull().assert().isInstanceOf(OutOfMemoryError::class.java)
            assertAllLateClosed(compScope, "compensate fatal")
        }

    @Test
    fun `late afterAppend during appendAll on a member without one is refused and leaves readsAfterAppend false`():
        Unit = runBlocking {
        val scopes = CopyOnWriteArrayList<AttemptScope>()
        var observedTotal: Int? = null
        val model = modelWith(onPure = { state, cmd ->
            scopes += this as AttemptScope
            if (cmd.delta == 1) putResult("first", state.total)
            Decision.events(Ran("p", cmd.delta))
        })
        val base = InMemoryEventLog()
        var lateError: Throwable? = null
        val log = object : EventLog by base {
            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                // Member 2 has already evolved the shared mutable state from 1 to 3 before appendAll.
                lateError = runCatching {
                    scopes[0].afterAppend { observedTotal = 999 }
                }.exceptionOrNull()
                return base.appendAll(streams)
            }
        }
        val ref = model.type.ref("t", "batch-late-after")
        val kernel = Kernel(log, states = MapStates(), options = KernelOptions(recentRequests = 64))
        val outcomes = kernel.executeBatch(
            model,
            listOf(QueuedCommand(command(ref, Pure(1))), QueuedCommand(command(ref, Pure(2)))),
        )
        outcomes.forEach { it.assert().isInstanceOf(BatchOutcome.Done::class.java) }
        lateError.assert().isInstanceOf(Misuse.State::class.java)
        observedTotal.assert().isNull()
        scopes[0].readsAfterAppend.assert().isFalse()
    }

    @Test
    fun `refused afterAppend after attempt closes leaves readsAfterAppend false`(): Unit = runBlocking {
        lateinit var scope: AttemptScope
        val model = modelWith(onPure = { _, cmd ->
            scope = this as AttemptScope
            Decision.events(Ran("p", cmd.delta))
        })
        val ref = model.type.ref("t", "flag-false")
        Kernel(InMemoryEventLog()).execute(model, command(ref, Pure(1)))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        scope.readsAfterAppend.assert().isFalse()
        runCatching { scope.afterAppend { } }.exceptionOrNull().assert().isInstanceOf(Misuse.State::class.java)
        scope.readsAfterAppend.assert().isFalse()

        // Direct AttemptScope drains with null hook queues close atomically without any outer finally wrapper.
        val model2 = modelWith()
        val scopes = testScopes()
        val encode = scopes.encoder(model2)
        val emptyAfter = openScope(scopes, model2, "null-after", encode)
        emptyAfter.afterAppend()
        assertAllLateClosed(emptyAfter, "direct empty afterAppend")
        val emptyComp = openScope(scopes, model2, "null-comp", encode)
        emptyComp.compensate(CompensationReason.REJECTED)
        assertAllLateClosed(emptyComp, "direct empty compensate")
    }

    @Test
    fun `calls during append still take effect and putResult inside a compensation does not cut it short`(): Unit =
        runBlocking {
            // 1. onAppendFailure registered during append runs when append then refuses.
            val base = InMemoryEventLog()
            lateinit var failScope: DecideScope
            var compRan = false
            val failLog = object : EventLog by base {
                override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                    failScope.onAppendFailure { compRan = true }
                    return AppendOutcome.Rejected(IOException("refused"))
                }
            }
            val failModel = modelWith(onRun = { _, cmd ->
                failScope = this
                Decision.events(Ran(cmd.tag))
            })
            runCatching { Kernel(failLog).execute(failModel, command(failModel.type.ref("t", "da-1"), Run("a"))) }
                .exceptionOrNull().assert().isInstanceOf(IOException::class.java)
            compRan.assert().isTrue()

            // 2. putResult and already-flagged afterAppend registered during append still take effect on commit.
            lateinit var commitScope: DecideScope
            val afterTrail = CopyOnWriteArrayList<String>()
            val commitLog = object : EventLog by base {
                override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                    commitScope.putResult("duringAppend", "yes")
                    commitScope.afterAppend { afterTrail += "second" }
                    return base.append(stream, transport)
                }
            }
            val commitModel = modelWith(onRun = { _, cmd ->
                commitScope = this
                afterAppend { afterTrail += "first" }
                Decision.events(Ran(cmd.tag))
            })
            val committed = Kernel(commitLog)
                .execute(commitModel, command(commitModel.type.ref("t", "da-2"), Run("b"))) as CommandOutcome.Committed
            committed.results["duringAppend"].assert().isEqualTo("yes")
            afterTrail.assert().containsExactly("first", "second")

            // 3. putResult inside a running compensation does not throw or cut remaining undo logic short.
            var putError: Throwable? = null
            var undoCompleted = false
            val compModel = modelWith(onRun = { _, _ ->
                onAppendFailure {
                    putError = runCatching { putResult("ignored", 1) }.exceptionOrNull()
                    undoCompleted = true
                }
                Decision.reject("nope", "refused")
            })
            Kernel(base).execute(compModel, command(compModel.type.ref("t", "da-3"), Run("c")))
                .assert().isInstanceOf(CommandOutcome.Rejected::class.java)
            putError.assert().isNull()
            undoCompleted.assert().isTrue()
        }

    @Test
    fun `concurrent hook registration racing with drain close never accepts a hook that does not run`(): Unit =
        runBlocking {
            withTimeout(15.seconds) {
                val model = modelWith()
                val scopes = testScopes()
                val encode = scopes.encoder(model)
                val pool = Executors.newSingleThreadExecutor()
                try {
                    for (kind in listOf("compensate", "afterAppend")) {
                        for (seeded in listOf(false, true)) {
                            runHookCloseRace(kind, seeded, scopes, model, encode, pool)
                        }
                    }
                    runPutResultCloseRace(scopes, model, encode, pool)
                } finally {
                    pool.shutdownNow()
                }
            }
        }

    private suspend fun runHookCloseRace(
        kind: String,
        seeded: Boolean,
        scopes: AttemptScopes,
        model: AggregateModel<Counter>,
        encode: (AggregateRef, Any) -> Pair<String, tools.jackson.databind.node.ObjectNode>,
        pool: java.util.concurrent.ExecutorService,
    ) {
        val (registerOn, drain) = hookOps(kind)
        var totalAccepted = 0
        var totalRefused = 0
        var totalLost = 0
        repeat(400) { round ->
            val scope = openScope(scopes, model, "race-$kind-$seeded-$round", encode)
            val gate = if (seeded && round == 0) CountDownLatch(1) to CountDownLatch(1) else null
            if (seeded) {
                scope.registerOn {
                    gate?.first?.countDown()
                    gate?.second?.await(5, TimeUnit.SECONDS)
                }
            }
            val start = CountDownLatch(1)
            val drainDone = AtomicBoolean(false)
            val ran = AtomicInteger()
            val accepted = AtomicInteger()
            val refused = AtomicInteger()
            val worker = pool.submit {
                start.countDown()
                gate?.first?.await(5, TimeUnit.SECONDS)
                var checkedAfterDrain = false
                while (!checkedAfterDrain && !Thread.currentThread().isInterrupted) {
                    checkedAfterDrain = drainDone.get()
                    val done = AtomicBoolean(false)
                    val res = runCatching {
                        scope.registerOn {
                            ran.incrementAndGet()
                            done.set(true)
                        }
                    }
                    gate?.second?.countDown()
                    if (res.isFailure) {
                        res.exceptionOrNull().assert().isInstanceOf(Misuse.State::class.java)
                        refused.incrementAndGet()
                        break
                    }
                    accepted.incrementAndGet()
                    while (!done.get() && !drainDone.get() && !Thread.currentThread().isInterrupted) {
                        Thread.onSpinWait()
                    }
                }
            }
            start.await(5, TimeUnit.SECONDS).assert().isTrue()
            scope.drain()
            drainDone.set(true)
            worker.get(5, TimeUnit.SECONDS)
            totalAccepted += accepted.get()
            totalRefused += refused.get()
            totalLost += accepted.get() - ran.get()
        }
        totalLost.assert().describedAs("$kind seeded=$seeded lost hooks").isEqualTo(0)
        (totalRefused > 0).assert().describedAs("$kind seeded=$seeded refused control").isTrue()
        if (seeded) {
            (totalAccepted > 0).assert().describedAs("$kind seeded=$seeded accepted control").isTrue()
        }
    }

    private fun hookOps(kind: String): Pair<AttemptScope.(suspend () -> Unit) -> Unit, suspend AttemptScope.() -> Unit> =
        if (kind == "compensate") {
            Pair({ onAppendFailure(it) }, { compensate(CompensationReason.REJECTED) })
        } else {
            Pair({ afterAppend(it) }, { afterAppend() })
        }

    private suspend fun runPutResultCloseRace(
        scopes: AttemptScopes,
        model: AggregateModel<Counter>,
        encode: (AggregateRef, Any) -> Pair<String, tools.jackson.databind.node.ObjectNode>,
        pool: java.util.concurrent.ExecutorService,
    ) {
        var totalAccepted = 0
        var totalRefused = 0
        var totalLost = 0
        repeat(400) { round ->
            val scope = openScope(scopes, model, "race-res-$round", encode)
            val gate = if (round == 0) CountDownLatch(1) to CountDownLatch(1) else null
            scope.afterAppend {
                gate?.first?.countDown()
                gate?.second?.await(5, TimeUnit.SECONDS)
            }
            val start = CountDownLatch(1)
            val drainDone = AtomicBoolean(false)
            val acceptedKeys = CopyOnWriteArrayList<String>()
            val refused = AtomicInteger()
            val worker = pool.submit {
                start.countDown()
                gate?.first?.await(5, TimeUnit.SECONDS)
                var k = 0
                var checkedAfterDrain = false
                while (!checkedAfterDrain && !Thread.currentThread().isInterrupted) {
                    checkedAfterDrain = drainDone.get()
                    val key = "k-${k++}"
                    val res = runCatching { scope.putResult(key, k) }
                    gate?.second?.countDown()
                    if (res.isFailure) {
                        res.exceptionOrNull().assert().isInstanceOf(Misuse.State::class.java)
                        refused.incrementAndGet()
                        break
                    }
                    acceptedKeys += key
                }
            }
            start.await(5, TimeUnit.SECONDS).assert().isTrue()
            scope.afterAppend()
            val snapshot = scope.results()
            drainDone.set(true)
            worker.get(5, TimeUnit.SECONDS)
            totalAccepted += acceptedKeys.size
            totalRefused += refused.get()
            totalLost += acceptedKeys.count { it !in snapshot }
        }
        totalLost.assert().describedAs("putResult lost values").isEqualTo(0)
        (totalAccepted > 0).assert().describedAs("putResult accepted control").isTrue()
        (totalRefused > 0).assert().describedAs("putResult refused control").isTrue()
    }

    private fun testScopes(): AttemptScopes = AttemptScopes(
        ids = IdGenerators.DEFAULT,
        clock = { 1L },
        reservations = null,
        log = InMemoryEventLog(),
        options = KernelOptions(),
        commandTypes = CommandTypes.NONE,
        codec = EventCodec(),
    )

    private fun openScope(
        scopes: AttemptScopes,
        model: AggregateModel<Counter>,
        id: String,
        encode: (AggregateRef, Any) -> Pair<String, tools.jackson.databind.node.ObjectNode>,
    ): AttemptScope = scopes.open(
        command(model.type.ref("t", id), Run("r")),
        CachedState(Counter(), version = 0),
        wait = null,
        encode = encode,
    )
}
