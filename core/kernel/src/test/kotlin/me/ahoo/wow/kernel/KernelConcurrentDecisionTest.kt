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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** [ReservationStore] with per-digest hooks around [replace] (reserve writes and abandon writes). */
internal class GatedReservationStore(
    private val delegate: InMemoryReservationStore = InMemoryReservationStore(),
) : ReservationStore by delegate {
    private val reserveHooks = ConcurrentHashMap<String, suspend (Boolean) -> Boolean>()
    private val abandonHooks = ConcurrentHashMap<String, suspend () -> Unit>()
    private val beforeWriteHooks = ConcurrentHashMap<String, suspend (Int) -> Unit>()
    private val writeCounts = ConcurrentHashMap<String, AtomicInteger>()

    fun onReserve(scope: ReservationScope, name: String, hook: suspend (Boolean) -> Boolean) {
        reserveHooks[scope.digestOf(name)] = hook
    }

    fun onBeforeWrite(scope: ReservationScope, name: String, hook: suspend (Int) -> Unit) {
        beforeWriteHooks[scope.digestOf(name)] = hook
    }

    fun onAbandon(scope: ReservationScope, name: String, hook: suspend () -> Unit) {
        abandonHooks[scope.digestOf(name)] = hook
    }

    override suspend fun replace(
        scope: ReservationScope,
        digest: String,
        before: String?,
        after: String?,
    ): Boolean {
        if (after == null) {
            abandonHooks.remove(digest)?.invoke()
            return delegate.replace(scope, digest, before, after)
        }
        val nth = writeCounts.computeIfAbsent(digest) { AtomicInteger() }.incrementAndGet()
        beforeWriteHooks[digest]?.invoke(nth)
        val wrote = delegate.replace(scope, digest, before, after)
        val hook = reserveHooks.remove(digest) ?: return wrote
        return hook(wrote)
    }
}

/**
 * Concurrent child coroutines on [AttemptScope] (#11245): parallel children share one hold and lose zero keys,
 * schedules, results, or hooks; sibling failures and throwing reserves leave no stranded holds; overlapping
 * `reserve` and `release` satisfy the `DecideScope` contract.
 */
class KernelConcurrentDecisionTest {
    class Account {
        var name = ""
    }

    data class Run(val tag: String)
    data class Tick(val n: Int)
    data class Ran(val tag: String)

    enum class PriorKey { CONFIRMED, PENDING, ABSENT }

    private fun command(ref: AggregateRef, body: Any, seq: Int): Command<Any> =
        Command("cmd-$seq", "req-$seq", ref, body)

    private fun scopeOf(ref: AggregateRef) =
        ReservationScope.of(ref.type, ref.tenantId, NAMES, ReservationTenancy.TENANT)

    private fun modelWith(
        onRun: suspend DecideScope.(Account, Run) -> Decision = { _, c -> Decision.events(Ran(c.tag)) },
    ) = aggregate<Account>("test", "account") {
        initial { Account() }
        decideSuspending<Run>(Creation.ALLOWED) { state, cmd -> onRun(state, cmd) }
        decide<Tick>(Creation.ALLOWED) { _, _ -> Decision.NoOp }
        evolve<Ran> { name = it.tag }
    }

    @Test
    fun `sibling failure while reserve finishes writing abandons hold so another aggregate can take the key at once`(): Unit =
        runBlocking {
            withTimeout(10.seconds) {
                val log = InMemoryEventLog()
                val store = GatedReservationStore()
                val keys = TestKeys(store, log)
                val wroteKey = CompletableDeferred<Unit>()
                val model = modelWith { _, cmd ->
                    if (cmd.tag == "fail-sibling") {
                        coroutineScope {
                            async { reserve(NAMES, "contested") }
                            async {
                                wroteKey.await()
                                throw IllegalStateException("sibling failed")
                            }
                            awaitCancellation()
                        }
                    } else {
                        reserve(NAMES, "contested").assert().isTrue()
                        Decision.events(Ran(cmd.tag))
                    }
                }
                val ref1 = model.type.ref("t", "acc-sib-1")
                val ref2 = model.type.ref("t", "acc-sib-2")
                val rScope = scopeOf(ref1)
                store.onReserve(rScope, "contested") {
                    wroteKey.complete(Unit)
                    awaitCancellation()
                }
                val kernel = Kernel(log, reservations = store)
                val thrown = runCatching {
                    kernel.execute(model, command(ref1, Run("fail-sibling"), 1))
                }.exceptionOrNull()
                thrown.assert().isInstanceOf(IllegalStateException::class.java)
                keys.row(rScope, "contested").assert().isNull()
                kernel.execute(model, command(ref2, Run("take-now"), 2))
                    .assert().isInstanceOf(CommandOutcome.Committed::class.java)
                keys.settle(ref2).assert().isEmpty()
                keys.holder(rScope, "contested").assert().isEqualTo(ref2)
            }
        }

    @Test
    fun `reserve whose store wrote then threw is abandoned when decision catches and commits`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        val store = GatedReservationStore()
        val keys = TestKeys(store, log)
        val model = modelWith { _, cmd ->
            runCatching { reserve(NAMES, "ghost") }
                .exceptionOrNull().assert().isInstanceOf(StorageUnavailableException::class.java)
            Decision.events(Ran(cmd.tag))
        }
        val ref = model.type.ref("t", "acc-ghost")
        val rScope = scopeOf(ref)
        store.onReserve(rScope, "ghost") {
            throw StorageUnavailableException("dropped after write")
        }
        Kernel(log, reservations = store).execute(model, command(ref, Run("go"), 1))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        keys.row(rScope, "ghost").assert().isNull()
    }

    @ParameterizedTest
    @EnumSource(PriorKey::class)
    fun `release overlapping in-flight reserve leaves key claimed and preserves prior hold`(prior: PriorKey): Unit =
        runBlocking {
            withTimeout(10.seconds) {
                val log = InMemoryEventLog()
                val store = GatedReservationStore()
                val keys = TestKeys(store, log)
                val initModel = modelWith { _, _ ->
                    reserve(NAMES, "overlap").assert().isTrue()
                    Decision.events(Ran("init"))
                }
                val ref = initModel.type.ref("t", "ov-$prior")
                val rScope = scopeOf(ref)
                val kernel = Kernel(log, reservations = store)
                if (prior != PriorKey.ABSENT) {
                    kernel.execute(initModel, command(ref, Run("init"), 1))
                        .assert().isInstanceOf(CommandOutcome.Committed::class.java)
                    if (prior == PriorKey.CONFIRMED) keys.settle(ref).assert().isEmpty()
                }
                val reserveInStore = CompletableDeferred<Unit>()
                val released = CompletableDeferred<Unit>()
                store.onReserve(rScope, "overlap") { ok ->
                    reserveInStore.complete(Unit)
                    released.await()
                    ok
                }
                val overlapModel = modelWith { _, _ ->
                    coroutineScope {
                        val r = async { reserve(NAMES, "overlap") }
                        reserveInStore.await()
                        release(NAMES, "overlap")
                        released.complete(Unit)
                        r.await().assert().isTrue()
                    }
                    Decision.events(Ran("ov"))
                }
                kernel.execute(overlapModel, command(ref, Run("ov"), 2))
                    .assert().isInstanceOf(CommandOutcome.Committed::class.java)
                keys.settle(ref).assert().isEmpty()
                keys.holder(rScope, "overlap").assert().isEqualTo(ref)
            }
        }

    @Test
    fun `reserve then release while second reserve is in flight leaves key claimed`(): Unit = runBlocking {
        withTimeout(10.seconds) {
            val log = InMemoryEventLog()
            val store = GatedReservationStore()
            val keys = TestKeys(store, log)
            val firstEntered = CompletableDeferred<Unit>()
            val r2InStore = CompletableDeferred<Unit>()
            val releaseDone = CompletableDeferred<Unit>()
            val model = modelWith { _, _ ->
                coroutineScope {
                    val r1 = async { reserve(NAMES, "race") }
                    firstEntered.await()
                    val r2 = async { reserve(NAMES, "race") }
                    r2InStore.await()
                    r1.await().assert().isTrue()
                    release(NAMES, "race")
                    releaseDone.complete(Unit)
                    r2.await().assert().isTrue()
                }
                Decision.events(Ran("race"))
            }
            val ref = model.type.ref("t", "ov-r1-rel-r2")
            val rScope = scopeOf(ref)
            store.onBeforeWrite(rScope, "race") { nth ->
                if (nth == 1) {
                    firstEntered.complete(Unit)
                    r2InStore.await()
                } else if (nth == 2) {
                    r2InStore.complete(Unit)
                    releaseDone.await()
                }
            }
            Kernel(log, reservations = store).execute(model, command(ref, Run("go"), 1))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            keys.settle(ref).assert().isEmpty()
            keys.holder(rScope, "race").assert().isEqualTo(ref)
        }
    }

    @Test
    fun `after a throwing reserve, retry asks store again and release still enters stream`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        val store = GatedReservationStore()
        val keys = TestKeys(store, log)
        val model = modelWith { _, cmd ->
            if (cmd.tag == "seed") {
                reserve(NAMES, "k1").assert().isTrue()
                Decision.events(Ran("seed"))
            } else {
                runCatching { reserve(NAMES, "k2") }
                    .exceptionOrNull().assert().isInstanceOf(StorageUnavailableException::class.java)
                reserve(NAMES, "k2").assert().isTrue()
                runCatching { reserve(NAMES, "k1") }
                    .exceptionOrNull().assert().isInstanceOf(StorageUnavailableException::class.java)
                release(NAMES, "k1")
                Decision.events(Ran("retry"))
            }
        }
        val ref = model.type.ref("t", "retry-1")
        val rScope = scopeOf(ref)
        val kernel = Kernel(log, reservations = store)
        kernel.execute(model, command(ref, Run("seed"), 1))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        keys.settle(ref).assert().isEmpty()

        store.onReserve(rScope, "k2") { throw StorageUnavailableException("k2 down") }
        store.onReserve(rScope, "k1") { throw StorageUnavailableException("k1 down") }
        val committed = kernel.execute(model, command(ref, Run("retry"), 2)) as CommandOutcome.Committed
        committed.stream.keyChanges!!.released.map { it.digest }.assert().contains(rScope.digestOf("k1"))
        keys.settle(ref).assert().isEmpty()
        keys.holder(rScope, "k2").assert().isEqualTo(ref)
        keys.holder(rScope, "k1").assert().isNull()
    }

    @Test
    fun `parallel children of running afterAppend and onAppendFailure hooks register hooks that all run`(): Unit =
        runBlocking {
            val trail = CopyOnWriteArrayList<String>()
            val model = modelWith { _, cmd ->
                if (cmd.tag == "commit") {
                    afterAppend {
                        coroutineScope {
                            (1..8).map { i -> async(Dispatchers.Default) { afterAppend { trail += "a-$i" } } }
                                .awaitAll()
                        }
                    }
                    Decision.events(Ran("commit"))
                } else {
                    onAppendFailure {
                        coroutineScope {
                            (1..8).map { i -> async(Dispatchers.Default) { onAppendFailure { trail += "c-$i" } } }
                                .awaitAll()
                        }
                    }
                    Decision.reject("nope", "reject")
                }
            }
            val kernel = Kernel(InMemoryEventLog())
            val ref = model.type.ref("t", "hook-children")
            kernel.execute(model, command(ref, Run("commit"), 1))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            kernel.execute(model, command(ref, Run("reject"), 2))
                .assert().isInstanceOf(CommandOutcome.Rejected::class.java)
            trail.filter { it.startsWith("a-") }.toSet().assert().hasSize(8)
            trail.filter { it.startsWith("c-") }.toSet().assert().hasSize(8)
        }

    private suspend fun runStressRound(
        workers: Int,
        round: Int,
        shouldCommit: Boolean,
        dispatcher: CoroutineDispatcher,
    ) {
        val log = InMemoryEventLog()
        val store = InMemoryReservationStore()
        val keys = TestKeys(store, log)
        val afterRuns = AtomicInteger()
        val compRuns = AtomicInteger()
        val rule = ScheduleRule.at(SOON)
        val model = modelWith { _, cmd ->
            if (cmd.tag == "seed") {
                (0 until workers).forEach { idx ->
                    reserve(NAMES, "rel-$idx").assert().isTrue()
                    schedule("can-$idx", rule, Tick(idx))
                }
                Decision.events(Ran("seed"))
            } else {
                val barrier = CyclicBarrier(workers)
                coroutineScope {
                    (0 until workers).map { idx ->
                        async(dispatcher) {
                            barrier.await()
                            reserve(NAMES, "k-$idx").assert().isTrue()
                            release(NAMES, "rel-$idx")
                            schedule("s-$idx", rule, Tick(idx))
                            cancelSchedule("can-$idx")
                            putResult("r-$idx", idx)
                            afterAppend { afterRuns.incrementAndGet() }
                            onAppendFailure { compRuns.incrementAndGet() }
                        }
                    }.awaitAll()
                }
                if (shouldCommit) Decision.events(Ran(cmd.tag)) else Decision.reject("nope", "fail")
            }
        }
        val ref = model.type.ref("t", "stress-$shouldCommit-$round")
        val rScope = scopeOf(ref)
        val kernel = Kernel(log, reservations = store)
        kernel.execute(model, command(ref, Run("seed"), round * 2 + 1))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        keys.settle(ref).assert().isEmpty()
        val outcome = kernel.execute(model, command(ref, Run("r-$round"), round * 2 + 2))
        assertStressOutcome(outcome, shouldCommit, workers, round, ref, rScope, keys, afterRuns, compRuns)
    }

    @Suppress("LongParameterList")
    private suspend fun assertStressOutcome(
        outcome: CommandOutcome,
        shouldCommit: Boolean,
        workers: Int,
        round: Int,
        ref: AggregateRef,
        rScope: ReservationScope,
        keys: TestKeys,
        afterRuns: AtomicInteger,
        compRuns: AtomicInteger,
    ) {
        if (shouldCommit) {
            val committed = outcome as CommandOutcome.Committed
            val changes = committed.stream.keyChanges!!
            changes.reserved.assert().hasSize(workers)
            changes.released.assert().hasSize(workers)
            val holdId = changes.hold!!
            (0 until workers).forEach { idx ->
                val row = keys.row(rScope, "k-$idx")
                row.assert().describedAs("round=$round k-$idx").isNotNull()
                row!!.holds.map { it.id }.assert().containsExactly(holdId)
            }
            val expectedSchedules = (0 until workers).map { "s-$it" }.toTypedArray()
            committed.schedules.keys.assert().containsExactlyInAnyOrder(*expectedSchedules)
            committed.results.assert().hasSize(workers)
            afterRuns.get().assert().isEqualTo(workers)
            compRuns.get().assert().isEqualTo(0)
            keys.settle(ref).assert().isEmpty()
            (0 until workers).forEach { idx -> keys.holder(rScope, "rel-$idx").assert().isNull() }
        } else {
            outcome.assert().isInstanceOf(CommandOutcome.Rejected::class.java)
            compRuns.get().assert().isEqualTo(workers)
            afterRuns.get().assert().isEqualTo(0)
            (0 until workers).forEach { idx ->
                keys.row(rScope, "k-$idx").assert().isNull()
                keys.holder(rScope, "rel-$idx").assert().isEqualTo(ref)
            }
        }
    }

    @Test
    fun `fatal reserve error rethrows immediately and double release after reserve is idempotent`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        val store = GatedReservationStore()
        val keys = TestKeys(store, log)
        val model = modelWith { _, cmd ->
            if (cmd.tag == "fatal") {
                reserve(NAMES, "oom-key")
                Decision.events(Ran("fatal"))
            } else {
                reserve(NAMES, "dr").assert().isTrue()
                release(NAMES, "dr")
                release(NAMES, "dr")
                Decision.events(Ran("dr"))
            }
        }
        val ref1 = model.type.ref("t", "fatal-res")
        store.onReserve(scopeOf(ref1), "oom-key") { throw OutOfMemoryError("reserve oom") }
        val kernel = Kernel(log, reservations = store)
        runCatching { kernel.execute(model, command(ref1, Run("fatal"), 1)) }
            .exceptionOrNull().assert().isInstanceOf(OutOfMemoryError::class.java)

        val ref2 = model.type.ref("t", "dr-res")
        kernel.execute(model, command(ref2, Run("double-release"), 2))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        keys.row(scopeOf(ref2), "dr").assert().isNull()
    }

    @Test
    fun `concurrent throwing reserve does not overwrite a key claimed by its sibling`(): Unit = runBlocking {
        withTimeout(10.seconds) {
            val log = InMemoryEventLog()
            val store = GatedReservationStore()
            val keys = TestKeys(store, log)
            val firstEntered = CompletableDeferred<Unit>()
            val r2Started = CompletableDeferred<Unit>()
            val r1Done = CompletableDeferred<Unit>()
            val model = modelWith { _, _ ->
                coroutineScope {
                    val r1 = async { reserve(NAMES, "win") }
                    firstEntered.await()
                    val r2 = async { runCatching { reserve(NAMES, "win") } }
                    r2Started.await()
                    r1.await().assert().isTrue()
                    r1Done.complete(Unit)
                    r2.await().exceptionOrNull().assert().isInstanceOf(StorageUnavailableException::class.java)
                }
                Decision.events(Ran("win"))
            }
            val ref = model.type.ref("t", "win-res")
            val rScope = scopeOf(ref)
            store.onBeforeWrite(rScope, "win") { nth ->
                if (nth == 1) {
                    firstEntered.complete(Unit)
                    r2Started.await()
                } else if (nth == 2) {
                    r2Started.complete(Unit)
                    r1Done.await()
                    throw StorageUnavailableException("r2 failed")
                }
            }
            Kernel(log, reservations = store).execute(model, command(ref, Run("win"), 1))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            keys.settle(ref).assert().isEmpty()
            keys.holder(rScope, "win").assert().isEqualTo(ref)
        }
    }

    @Test
    fun `parallel async children share one hold and lose zero keys schedules results or hooks`(): Unit = runBlocking {
        val workers = 8
        val rounds = 25
        val pool = Executors.newFixedThreadPool(workers)
        val dispatcher = pool.asCoroutineDispatcher()
        try {
            listOf(true, false).forEach { shouldCommit ->
                repeat(rounds) { round -> runStressRound(workers, round, shouldCommit, dispatcher) }
            }
        } finally {
            dispatcher.close()
            pool.shutdownNow()
        }
    }

    private companion object {
        const val NAMES = "names"
        val SOON: Instant = Instant.ofEpochMilli(1_700_000_000_000L)
    }
}
