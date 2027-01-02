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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.node.NullNode
import java.io.IOException
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

/**
 * Attempt sealing and late-completing reservations on [AttemptScope] (#11219, #11245, #11263):
 * once the decision has ended, schedule and key calls fail with [Misuse.State], late `reserve` calls abandon holds not
 * named by the stream (even under `AppendOutcome.Unknown` or a cancelled job) while keeping a committed equal key's
 * hold, and `putResult` after `execute` returns fails with [Misuse.State] and leaves `Committed.results` unchanged.
 */
class KernelAttemptSealTest {
    class Account {
        var name = ""
    }

    data class Run(val tag: String)
    data class Pure(val tag: String)
    data class Tick(val n: Int)
    data class Ran(val tag: String)

    enum class LateStage {
        DURING_APPEND,
        AFTER_COMMIT,
        AFTER_UNKNOWN,
        AFTER_FATAL,
        AFTER_REJECTION,
    }

    private class MapStates : StateCache {
        private val cache = ConcurrentHashMap<AggregateRef, CachedState>()
        override fun take(ref: AggregateRef): CachedState? = cache.remove(ref)
        override fun put(ref: AggregateRef, state: CachedState) {
            cache[ref] = state
        }
    }

    private fun command(ref: AggregateRef, body: Any, seq: Int): Command<Any> =
        Command("cmd-$seq", "req-$seq", ref, body)

    private fun scopeOf(ref: AggregateRef) =
        ReservationScope.of(ref.type, ref.tenantId, NAMES, ReservationTenancy.TENANT)

    private fun modelWith(
        onRun: suspend DecideScope.(Account, Run) -> Decision = { _, c -> Decision.events(Ran(c.tag)) },
        onPure: DecideScope.(Account, Pure) -> Decision = { _, c -> Decision.events(Ran(c.tag)) },
    ) = aggregate<Account>("test", "account") {
        initial { Account() }
        decideSuspending<Run>(Creation.ALLOWED) { state, cmd -> onRun(state, cmd) }
        decide<Pure>(Creation.ALLOWED) { state, cmd -> onPure(state, cmd) }
        decide<Tick>(Creation.ALLOWED) { _, _ -> Decision.NoOp }
        evolve<Ran> { name = it.tag }
    }

    private suspend fun lateCallsOn(scope: DecideScope): List<Throwable?> {
        val rule = ScheduleRule.at(SOON)
        return listOf(
            runCatching { scope.schedule("late-s", rule, Tick(1)) }.exceptionOrNull(),
            runCatching { scope.cancelSchedule("late-s") }.exceptionOrNull(),
            runCatching { scope.release(NAMES, "late-rel") }.exceptionOrNull(),
            runCatching { scope.reserve(NAMES, "late-res") }.exceptionOrNull(),
        )
    }

    private fun assertAllMisuseState(failures: List<Throwable?>, label: String) {
        failures.assert().describedAs(label).hasSize(4)
        failures.forEach { it.assert().describedAs(label).isInstanceOf(Misuse.State::class.java) }
    }

    @ParameterizedTest
    @EnumSource(LateStage::class)
    fun `late reserve answered after decision end throws Misuse State and leaves no stranded hold`(
        stage: LateStage,
    ): Unit = runBlocking {
        withTimeout(10.seconds) {
            val baseLog = InMemoryEventLog()
            val store = GatedReservationStore()
            val keys = TestKeys(store, baseLog)
            val writeDone = CompletableDeferred<Unit>()
            val releaseLate = CompletableDeferred<Unit>()
            val detached = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            var lateResult: Deferred<Result<Boolean>>? = null
            val model = modelWith(
                onRun = { _, cmd ->
                    lateResult = detached.async { runCatching { reserve(NAMES, "late-key") } }
                    writeDone.await()
                    if (stage == LateStage.AFTER_REJECTION) {
                        Decision.reject("nope", "refused")
                    } else {
                        Decision.events(Ran(cmd.tag))
                    }
                },
            )
            val ref = model.type.ref("t", "acc-$stage")
            val rScope = scopeOf(ref)
            store.onReserve(rScope, "late-key") { wrote ->
                writeDone.complete(Unit)
                releaseLate.await()
                wrote
            }
            val log = object : EventLog by baseLog {
                override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                    when (stage) {
                        LateStage.DURING_APPEND -> {
                            releaseLate.complete(Unit)
                            lateResult!!.await()
                            baseLog.append(stream, transport)
                        }
                        LateStage.AFTER_UNKNOWN -> AppendOutcome.Unknown(IOException("lost"))
                        LateStage.AFTER_FATAL -> throw OutOfMemoryError("append fatal")
                        else -> baseLog.append(stream, transport)
                    }
            }
            try {
                runCatching { Kernel(log, reservations = store).execute(model, command(ref, Run("go"), 1)) }
                releaseLate.complete(Unit)
                val outcome = lateResult!!.await()
                outcome.exceptionOrNull().assert().describedAs(stage.name).isInstanceOf(Misuse.State::class.java)
                keys.row(rScope, "late-key").assert().describedAs(stage.name).isNull()
            } finally {
                detached.cancel()
            }
        }
    }

    @Test
    fun `late equal reserve whose write lands after compensation abandon is cleaned up`(): Unit = runBlocking {
        withTimeout(10.seconds) {
            val baseLog = InMemoryEventLog()
            val store = GatedReservationStore()
            val keys = TestKeys(store, baseLog)
            val firstEntered = CompletableDeferred<Unit>()
            val r2Started = CompletableDeferred<Unit>()
            val r2Finish = CompletableDeferred<Unit>()
            val detached = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            var r2Deferred: Deferred<Result<Boolean>>? = null
            val model = modelWith(
                onRun = { _, cmd ->
                    val first = async { reserve(NAMES, "same") }
                    firstEntered.await()
                    r2Deferred = detached.async { runCatching { reserve(NAMES, "same") } }
                    r2Started.await()
                    first.await().assert().isTrue()
                    Decision.events(Ran(cmd.tag))
                },
            )
            val ref = model.type.ref("t", "acc-late-eq")
            val rScope = scopeOf(ref)
            store.onBeforeWrite(rScope, "same") { nth ->
                if (nth == 1) {
                    firstEntered.complete(Unit)
                    r2Started.await()
                } else if (nth == 2) {
                    r2Started.complete(Unit)
                    r2Finish.await()
                }
            }
            val log = object : EventLog by baseLog {
                override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                    AppendOutcome.Rejected(IOException("rejected"))
            }
            try {
                runCatching { Kernel(log, reservations = store).execute(model, command(ref, Run("go"), 1)) }
                keys.row(rScope, "same").assert().isNull()
                r2Finish.complete(Unit)
                val r2 = r2Deferred!!.await()
                r2.exceptionOrNull().assert().isInstanceOf(Misuse.State::class.java)
                keys.row(rScope, "same").assert().isNull()
            } finally {
                detached.cancel()
            }
        }
    }

    @Test
    fun `late equal reserve of a claimed key keeps the committed hold under Committed and Unknown-then-visible`(): Unit =
        runBlocking {
            withTimeout(10.seconds) {
                listOf(false, true).forEachIndexed { idx, unknown ->
                    val baseLog = InMemoryEventLog()
                    val store = GatedReservationStore()
                    val keys = TestKeys(store, baseLog)
                    val firstEntered = CompletableDeferred<Unit>()
                    val r2Started = CompletableDeferred<Unit>()
                    val r2Release = CompletableDeferred<Unit>()
                    val detached = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    var r2Res: Deferred<Result<Boolean>>? = null
                    val model = modelWith(
                        onRun = { _, cmd ->
                            val first = async { reserve(NAMES, "keep") }
                            firstEntered.await()
                            r2Res = detached.async { runCatching { reserve(NAMES, "keep") } }
                            r2Started.await()
                            first.await().assert().isTrue()
                            Decision.events(Ran(cmd.tag))
                        },
                    )
                    val ref = model.type.ref("t", "keep-$idx")
                    val rScope = scopeOf(ref)
                    store.onBeforeWrite(rScope, "keep") { nth ->
                        if (nth == 1) {
                            firstEntered.complete(Unit)
                            r2Started.await()
                        } else if (nth == 2) {
                            r2Started.complete(Unit)
                            r2Release.await()
                        }
                    }
                    val log = object : EventLog by baseLog {
                        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                            val committed = baseLog.append(stream, transport)
                            return if (unknown) {
                                AppendOutcome.Unknown(IOException("timeout after commit"))
                            } else {
                                committed
                            }
                        }
                    }
                    try {
                        Kernel(log, reservations = store).execute(model, command(ref, Run("go"), idx + 1))
                        r2Release.complete(Unit)
                        val r2 = r2Res!!.await()
                        r2.exceptionOrNull().assert().isInstanceOf(Misuse.State::class.java)
                        keys.settle(ref).assert().isEmpty()
                        keys.holder(rScope, "keep").assert().isEqualTo(ref)
                    } finally {
                        detached.cancel()
                    }
                }
            }
        }

    @Test
    fun `late reserve returning false stays false without throwing Misuse State or abandoning another holder`(): Unit =
        runBlocking {
            withTimeout(10.seconds) {
                val log = InMemoryEventLog()
                val store = GatedReservationStore()
                val keys = TestKeys(store, log)
                val probeEntered = CompletableDeferred<Unit>()
                val releaseLate = CompletableDeferred<Unit>()
                val detached = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                var lateRes: Deferred<Result<Boolean>>? = null
                val model = modelWith(
                    onRun = { _, cmd ->
                        lateRes = detached.async { runCatching { reserve(NAMES, "owned") } }
                        probeEntered.await()
                        Decision.events(Ran(cmd.tag))
                    },
                )
                val other = model.type.ref("t", "other-owner")
                val ref = model.type.ref("t", "acc-late-false")
                val rScope = scopeOf(ref)
                keys.reserve(rScope, "owned", other, "req-other")
                store.onReserve(rScope, "owned") { wrote ->
                    probeEntered.complete(Unit)
                    releaseLate.await()
                    wrote
                }
                try {
                    Kernel(log, reservations = store).execute(model, command(ref, Run("go"), 1))
                        .assert().isInstanceOf(CommandOutcome.Committed::class.java)
                    releaseLate.complete(Unit)
                    lateRes!!.await().getOrThrow().assert().isFalse()
                    keys.holder(rScope, "owned").assert().isEqualTo(other)
                } finally {
                    detached.cancel()
                }
            }
        }

    @Test
    fun `sealed window refuses schedule cancelSchedule release and reserve in append Unknown fatal and batch`(): Unit =
        runBlocking {
            val baseLog = InMemoryEventLog()
            val store = InMemoryReservationStore()
            lateinit var captured: DecideScope
            val model = modelWith(
                onRun = { _, cmd ->
                    captured = this
                    Decision.events(Ran(cmd.tag))
                },
                onPure = { _, cmd ->
                    captured = this
                    Decision.events(Ran(cmd.tag))
                },
            )
            var inAppend = emptyList<Throwable?>()
            val appendLog = object : EventLog by baseLog {
                override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                    inAppend = lateCallsOn(captured)
                    return baseLog.append(stream, transport)
                }
            }
            Kernel(appendLog, reservations = store).execute(model, command(model.type.ref("t", "s1"), Run("a"), 1))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            assertAllMisuseState(inAppend, "in append")

            val unknownLog = object : EventLog by baseLog {
                override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                    AppendOutcome.Unknown(IOException("unknown"))
            }
            Kernel(unknownLog, reservations = store).execute(model, command(model.type.ref("t", "s2"), Run("b"), 2))
                .assert().isInstanceOf(CommandOutcome.Unknown::class.java)
            assertAllMisuseState(lateCallsOn(captured), "after unknown")

            val fatalLog = object : EventLog by baseLog {
                override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                    throw OutOfMemoryError("fatal append")
            }
            runCatching {
                Kernel(fatalLog, reservations = store).execute(model, command(model.type.ref("t", "s3"), Run("c"), 3))
            }.exceptionOrNull().assert().isInstanceOf(OutOfMemoryError::class.java)
            assertAllMisuseState(lateCallsOn(captured), "after fatal")

            var inBatch = emptyList<Throwable?>()
            val batchLog = object : EventLog by baseLog {
                override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                    inBatch = lateCallsOn(captured)
                    return baseLog.appendAll(streams)
                }
            }
            val batchKernel = Kernel(
                batchLog,
                reservations = store,
                states = MapStates(),
                options = KernelOptions(recentRequests = 64),
            )
            batchKernel.executeBatch(model, listOf(QueuedCommand(command(model.type.ref("t", "s4"), Pure("d"), 4))))
            assertAllMisuseState(inBatch, "in batch")
        }

    @Test
    fun `putResult after execute returns fails with Misuse State and leaves Committed results unchanged`(): Unit =
        runBlocking {
            lateinit var captured: DecideScope
            val model = modelWith(
                onPure = { _, cmd ->
                    captured = this
                    putResult("k", "v1")
                    Decision.events(Ran(cmd.tag))
                },
            )
            val ref = model.type.ref("t", "acc-res")
            val committed = Kernel(InMemoryEventLog()).execute(model, command(ref, Pure("go"), 1))
                as CommandOutcome.Committed
            committed.results.assert().isEqualTo(mapOf("k" to "v1"))
            runCatching { captured.putResult("k", "v2") }.exceptionOrNull()
                .assert().isInstanceOf(Misuse.State::class.java)
            runCatching { captured.putResult("late", "x") }.exceptionOrNull()
                .assert().isInstanceOf(Misuse.State::class.java)
            committed.results.assert().isEqualTo(mapOf("k" to "v1"))
        }

    @Test
    fun `putResult snapshots mutable values as immutable JSON values isolated from later mutation`(): Unit =
        runBlocking {
            class Box(var count: Int, val tags: MutableList<String>)

            val list = mutableListOf("a")
            val map = mutableMapOf<String, Any?>("nested" to mutableListOf(1), "empty" to null)
            val box = Box(1, mutableListOf("x"))
            val model = modelWith(
                onPure = { _, cmd ->
                    putResult("list", list)
                    putResult("map", map)
                    putResult("box", box)
                    putResult("price", BigDecimal("2.50"))
                    putResult("whole", BigDecimal("1E+3"))
                    putResult("bigInt", BigInteger("123456789012345678901234567890"))
                    // Mutate every input after putResult while deciding.
                    list.add("b")
                    @Suppress("UNCHECKED_CAST")
                    (map["nested"] as MutableList<Int>).add(2)
                    map["extra"] = "mutated"
                    box.count = 99
                    box.tags.add("y")
                    Decision.events(Ran(cmd.tag))
                },
            )
            val ref = model.type.ref("t", "acc-snap")
            val committed = Kernel(InMemoryEventLog()).execute(model, command(ref, Pure("go"), 1))
                as CommandOutcome.Committed

            committed.results["list"].assert().isEqualTo(listOf("a"))
            committed.results["map"].assert().isEqualTo(mapOf("nested" to listOf(1), "empty" to null))
            committed.results["box"].assert().isEqualTo(mapOf("count" to 1, "tags" to listOf("x")))
            committed.results["price"].assert().isEqualTo(BigDecimal("2.50"))
            (committed.results["price"] as BigDecimal).scale().assert().isEqualTo(2)
            committed.results["whole"].assert().isEqualTo(1000)
            committed.results["bigInt"].assert().isEqualTo(BigInteger("123456789012345678901234567890"))

            // Stored containers themselves are unmodifiable.
            @Suppress("UNCHECKED_CAST")
            runCatching { (committed.results as MutableMap<String, Any>)["late"] = "x" }.exceptionOrNull()
                .assert().isInstanceOf(UnsupportedOperationException::class.java)
            @Suppress("UNCHECKED_CAST")
            runCatching { (committed.results["list"] as MutableList<Any?>).add("c") }.exceptionOrNull()
                .assert().isInstanceOf(UnsupportedOperationException::class.java)
            @Suppress("UNCHECKED_CAST")
            runCatching { (committed.results["map"] as MutableMap<String, Any?>)["k"] = "v" }.exceptionOrNull()
                .assert().isInstanceOf(UnsupportedOperationException::class.java)

            // Values that serialize to JSON null are refused fast.
            val nullModel = modelWith(
                onPure = { _, cmd ->
                    putResult("bad", NullNode.instance)
                    Decision.events(Ran(cmd.tag))
                },
            )
            val nullCmd = command(model.type.ref("t", "acc-null"), Pure("go"), 2)
            runCatching { Kernel(InMemoryEventLog()).execute(nullModel, nullCmd) }
                .exceptionOrNull().assert().isInstanceOf(Misuse.Argument::class.java)
        }

    @Test
    fun `putResult refuses single-pass iterables before iteration and isolates custom array mappers`(): Unit =
        runBlocking {
            val topOnce = listOf("a", "b").iterator()
            val singlePassTop = modelWith(
                onPure = { _, cmd ->
                    putResult("items", Iterable { topOnce })
                    Decision.events(Ran(cmd.tag))
                },
            )
            val topCmd = command(singlePassTop.type.ref("t", "acc-once-top"), Pure("go"), 3)
            runCatching { Kernel(InMemoryEventLog()).execute(singlePassTop, topCmd) }
                .exceptionOrNull().assert().isInstanceOf(Misuse.State::class.java)
            topOnce.next().assert().isEqualTo("a")

            val nestedOnce = listOf("x", "y").iterator()
            val singlePassNested = modelWith(
                onPure = { _, cmd ->
                    putResult("wrap", mapOf("items" to Iterable { nestedOnce }))
                    Decision.events(Ran(cmd.tag))
                },
            )
            val nestedCmd = command(singlePassNested.type.ref("t", "acc-once-nested"), Pure("go"), 4)
            runCatching { Kernel(InMemoryEventLog()).execute(singlePassNested, nestedCmd) }
                .exceptionOrNull().assert().isInstanceOf(Misuse.State::class.java)
            nestedOnce.next().assert().isEqualTo("x")

            val arrayMapper = StateJson.mapper.rebuild()
                .enable(DeserializationFeature.USE_JAVA_ARRAY_FOR_JSON_ARRAY)
                .build()
            val customModel = modelWith(
                onPure = { _, cmd ->
                    putResult("nested", mapOf("arr" to listOf("a", listOf("b"))))
                    Decision.events(Ran(cmd.tag))
                },
            )
            val customCommitted = Kernel(InMemoryEventLog(), codec = EventCodec(arrayMapper))
                .execute(customModel, command(customModel.type.ref("t", "acc-custom"), Pure("go"), 5))
                as CommandOutcome.Committed

            @Suppress("UNCHECKED_CAST")
            val outer = customCommitted.results["nested"] as Map<String, Any?>
            outer["arr"].assert().isEqualTo(listOf("a", listOf("b")))
            @Suppress("UNCHECKED_CAST")
            runCatching { (outer["arr"] as MutableList<Any?>)[0] = "z" }.exceptionOrNull()
                .assert().isInstanceOf(UnsupportedOperationException::class.java)
        }

    @Test
    fun `late reserve under cancelled job still abandons under NonCancellable`(): Unit = runBlocking {
        withTimeout(10.seconds) {
            val log = InMemoryEventLog()
            val store = GatedReservationStore()
            val keys = TestKeys(store, log)
            val wrote = CompletableDeferred<Unit>()
            val detached = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            var lateJob: Deferred<Throwable?>? = null
            val model = modelWith(
                onRun = { _, cmd ->
                    lateJob = detached.async { runCatching { reserve(NAMES, "c-key") }.exceptionOrNull() }
                    wrote.await()
                    Decision.events(Ran(cmd.tag))
                },
            )
            val ref = model.type.ref("t", "acc-cancel")
            val rScope = scopeOf(ref)
            val abandonCompleted = AtomicBoolean(false)
            store.onReserve(rScope, "c-key") {
                wrote.complete(Unit)
                awaitCancellation()
            }
            store.onAbandon(rScope, "c-key") {
                // A real cancellable suspension point so removing NonCancellable fails this test deterministically.
                yield()
                currentCoroutineContext().ensureActive()
                abandonCompleted.set(true)
            }
            try {
                Kernel(log, reservations = store).execute(model, command(ref, Run("1"), 1))
                    .assert().isInstanceOf(CommandOutcome.Committed::class.java)
                lateJob!!.cancel(CancellationException("caller cancelled"))
                detached.coroutineContext[Job]?.children?.forEach { it.join() }
                abandonCompleted.get().assert().isTrue()
                keys.row(rScope, "c-key").assert().isNull()
            } finally {
                detached.cancel()
            }
        }
    }

    @Test
    fun `schedule whose encode finishes after seal throws Misuse State`(): Unit = runBlocking {
        val encodeEntered = CountDownLatch(1)
        val allowEncode = CountDownLatch(1)
        val detached = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val model = modelWith()
        val ref = model.type.ref("t", "seal-encode")
        val scopes = AttemptScopes(
            ids = IdGenerators.DEFAULT,
            clock = { 1L },
            reservations = null,
            log = InMemoryEventLog(),
            options = KernelOptions(),
            commandTypes = CommandTypes.NONE,
            codec = EventCodec(),
        )
        val realEncode = scopes.encoder(model)
        val scope = scopes.open(
            command(ref, Run("go"), 1),
            CachedState(Account(), version = 0),
            wait = null,
            encode = { target, body ->
                encodeEntered.countDown()
                allowEncode.await(5, TimeUnit.SECONDS).assert().isTrue()
                realEncode(target, body)
            },
        )
        try {
            val lateSchedule = detached.async {
                runCatching { scope.schedule("blocked", ScheduleRule.at(SOON), Tick(1)) }.exceptionOrNull()
            }
            encodeEntered.await(5, TimeUnit.SECONDS).assert().isTrue()
            scope.seal()
            allowEncode.countDown()
            val thrown = withTimeout(5.seconds) { lateSchedule.await() }
            thrown.assert().isInstanceOf(Misuse.State::class.java)
            scope.scheduleEvents().assert().isEmpty()
        } finally {
            allowEncode.countDown()
            detached.cancel()
        }
    }

    @Test
    fun `late reserve suppresses non-fatal abandon failure and throws fatal abandon error`(): Unit = runBlocking {
        suspend fun runLateAbandon(key: String, abandonError: Throwable): Throwable? {
            val store = GatedReservationStore()
            val wrote = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val detached = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            var lateRes: Deferred<Throwable?>? = null
            val model = modelWith(
                onRun = { _, cmd ->
                    lateRes = detached.async { runCatching { reserve(NAMES, key) }.exceptionOrNull() }
                    wrote.await()
                    Decision.events(Ran(cmd.tag))
                },
            )
            val ref = model.type.ref("t", "ab-$key")
            val rScope = scopeOf(ref)
            store.onReserve(rScope, key) { ok ->
                wrote.complete(Unit)
                release.await()
                ok
            }
            store.onAbandon(rScope, key) { throw abandonError }
            return try {
                Kernel(InMemoryEventLog(), reservations = store).execute(model, command(ref, Run("go"), 1))
                release.complete(Unit)
                withTimeout(5.seconds) { lateRes!!.await() }
            } finally {
                detached.cancel()
            }
        }

        val nonFatal = runLateAbandon("fail-ab", IOException("abandon boom"))
        nonFatal.assert().isInstanceOf(Misuse.State::class.java)
        nonFatal!!.suppressed.any { it is IOException }.assert().isTrue()

        mapOf(
            "fatal-ab" to OutOfMemoryError("abandon oom"),
            "caused-ab" to IOException("abandon boom", OutOfMemoryError("abandon oom")),
            "suppressed-ab" to IOException("abandon boom").apply { addSuppressed(OutOfMemoryError("abandon oom")) },
        ).forEach { (key, failure) ->
            val fatal = runLateAbandon(key, failure)
            fatal.assert().describedAs(key).isInstanceOf(OutOfMemoryError::class.java)
            fatal!!.suppressed.any { it is Misuse.State }.assert().describedAs(key).isTrue()
        }
    }

    private companion object {
        const val NAMES = "names"
        val SOON: Instant = Instant.ofEpochMilli(1_700_000_000_000L)
    }
}
