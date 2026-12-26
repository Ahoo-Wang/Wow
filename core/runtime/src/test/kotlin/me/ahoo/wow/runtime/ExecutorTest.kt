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

package me.ahoo.wow.runtime

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.TraceContext
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

class ExecutorTest {
    data class Add(val amount: Int)
    data class Hold(val gate: String)
    data class Push(val amount: Int)
    data class Fail(val reason: String)
    data class Exhaust(val reason: String)
    data class Recurse(val depth: Int)
    data class Sleep(val millis: Long)
    data class Added(val amount: Int)

    class Counter(val id: String) {
        var total = 0
    }

    private val gates = HashMap<String, CompletableDeferred<Unit>>()

    /** Completed once a [Hold] command is deciding, suspended on its gate inside its aggregate's lane. */
    private val holding = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val inside = AtomicInteger()
    private val overlaps = AtomicInteger()

    private val model = aggregate<Counter>("test", "counter") {
        initial { Counter(it.id) }
        decideSuspending<Add>(Creation.ALLOWED) { _, body ->
            if (inside.incrementAndGet() > 1) {
                overlaps.incrementAndGet()
            }
            yield()
            inside.decrementAndGet()
            Decision.events(Added(body.amount))
        }
        decideSuspending<Hold>(Creation.ALLOWED) { _, body ->
            holding.computeIfAbsent(body.gate) { CompletableDeferred() }.complete(Unit)
            gates.getValue(body.gate).await()
            Decision.events(Added(0))
        }
        decide<Push>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        decideSuspending<Sleep>(Creation.ALLOWED) { _, body ->
            delay(body.millis)
            Decision.events(Added(0))
        }
        decide<Fail>(Creation.ALLOWED) { _, body -> throw UnsupportedOperationException("failed ${body.reason}") }
        decide<Exhaust>(Creation.ALLOWED) { _, body -> throw OutOfMemoryError("not really: ${body.reason}") }
        decide<Recurse>(Creation.ALLOWED) { _, _ -> throw StackOverflowError() }
        evolve<Added> { total += it.amount }
    }
    private val cache = LruStateCache(capacity = 16)
    private val executor = Executor(Kernel(InMemoryEventLog(), states = cache))
    private val sequence = AtomicInteger()

    private fun command(id: String, body: Any): Command<Any> {
        val n = sequence.incrementAndGet()
        return Command("c-$n", "r-$n", model.type.ref("t", id), body)
    }

    @Test
    fun `a fatal error is the node's and fails its caller, and the aggregate's lane moves on`(): Unit = runBlocking {
        // X-80: recorded once by the executor, whoever runs the command.
        val fatals = NodeFatals("node-1")
        val recording = Executor(Kernel(InMemoryEventLog(), states = cache), fatals = fatals)
        assertThrows<OutOfMemoryError> { recording.execute(model, command("a", Exhaust("x"))) }
        fatals.first!!.component.assert().isEqualTo(Component.EXECUTOR)
        fatals.first!!.name.assert().isEqualTo(model.type.toString())
        fatals.first!!.error.assert().isEqualTo(OutOfMemoryError::class.java.name)
        recording.execute(model, command("a", Add(1))).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        recording.activeLanes.assert().isEqualTo(0)
        recording.commandsInFlight.assert().isEqualTo(0)
    }

    @Test
    fun `a stack overflow fails its command alone, never the node`(): Unit = runBlocking {
        val fatals = NodeFatals("node-1")
        val recording = Executor(Kernel(InMemoryEventLog(), states = cache), fatals = fatals)
        assertThrows<StackOverflowError> { recording.execute(model, command("a", Recurse(1))) }
        fatals.isFatal.assert().isFalse()
        recording.execute(model, command("a", Add(1))).assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    /** A log no history loads from, for [failure], once it is set. */
    private class UnreadableLog(private val delegate: EventLog = InMemoryEventLog()) : EventLog by delegate {
        @Volatile
        var failure: Throwable? = null

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
            val thrown = failure ?: return delegate.read(ref, fromVersion, toVersion)
            return flow { throw thrown }
        }
    }

    /** What [count] commands queued on one aggregate fail with when its history does not load, for [failure]. */
    private suspend fun CoroutineScope.unloadable(
        count: Int,
        failure: Throwable,
        fatals: NodeFatals,
    ): List<Throwable?> {
        val id = "unloadable-${sequence.incrementAndGet()}"
        val log = UnreadableLog()
        val failing = Executor(Kernel(log), maxBatch = 4, fatals = fatals)
        val gate = CompletableDeferred<Unit>().also { gates[id] = it }
        val held = async(Dispatchers.Default) { failing.execute(model, command(id, Hold(id))) }
        withTimeout(TIMEOUT_MS) { holding.computeIfAbsent(id) { CompletableDeferred() }.await() }
        val queued = (1..count).map { amount ->
            async(Dispatchers.Default) { runCatching { failing.execute(model, command(id, Push(amount))) } }
        }
        waitQueued(failing, id, count)
        log.failure = failure
        gate.complete(Unit)
        held.await().assert().isInstanceOf(CommandOutcome.Committed::class.java)
        val failures = queued.awaitAll().map { it.exceptionOrNull() }
        failing.activeLanes.assert().isEqualTo(0)
        failing.commandsInFlight.assert().isEqualTo(0)
        return failures
    }

    @Test
    fun `a fatal error below what a command failed with is the node's, alone or in a batch`(): Unit = runBlocking {
        val away = { cause: Throwable? -> StorageUnavailableException("away", cause) }
        listOf(1, 2).forEach { count ->
            carrying(OutOfMemoryError("heap"), away).forEach { failure ->
                val fatals = NodeFatals("node-1")
                unloadable(count, failure, fatals).forEach {
                    it.assert().isInstanceOf(OutOfMemoryError::class.java).hasMessage("heap")
                }
                fatals.first!!.component.assert().isEqualTo(Component.EXECUTOR)
                fatals.first!!.name.assert().isEqualTo(model.type.toString())
                fatals.first!!.error.assert().isEqualTo(OutOfMemoryError::class.java.name)
            }
            listOf(overflown(away), cancelledByFatal()).forEach { failure ->
                val fatals = NodeFatals("node-1")
                unloadable(count, failure, fatals).forEach { it.assert().isInstanceOf(failure.javaClass) }
                fatals.isFatal.assert().describedAs(failure.toString()).isFalse()
            }
        }
    }

    @Test
    fun `commands of one aggregate run one at a time, in order, without conflicts`(): Unit = runBlocking {
        val outcomes = (1..64).map { amount ->
            async(Dispatchers.Default) { executor.execute(model, command("a", Add(amount))) }
        }.awaitAll()
        overlaps.get().assert().isEqualTo(0)
        outcomes.map { (it as CommandOutcome.Committed).stream.version }.sorted().assert().isEqualTo((1..64).toList())
        (cache.take(model.type.ref("t", "a"))!!.state as Counter).total.assert().isEqualTo((1..64).sum())
        executor.activeLanes.assert().isEqualTo(0)
    }

    @Test
    fun `an aggregate waiting on I-O does not hold up another`(): Unit = runBlocking {
        // The first command of the JVM pays its warm-up (codec, reflection): not inside the window measured below.
        executor.execute(model, command("warm", Add(1))).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        val gate = CompletableDeferred<Unit>().also { gates["g"] = it }
        val held = async(Dispatchers.Default) { executor.execute(model, command("slow", Hold("g"))) }
        // "slow" holds its lane, suspended on the gate, before "fast" starts: the overlap is certain, not raced.
        withTimeout(TIMEOUT_MS) { holding.computeIfAbsent("g") { CompletableDeferred() }.await() }
        // Never completes while "fast" waits on "slow": the timeout only turns that hang into a failure.
        withTimeout(TIMEOUT_MS) { executor.execute(model, command("fast", Add(1))) }
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        gate.complete(Unit)
        held.await().assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    @Test
    fun `a full lane refuses the next command`(): Unit = runBlocking {
        val small = Executor(Kernel(InMemoryEventLog()), laneCapacity = 1)
        val gate = CompletableDeferred<Unit>().also { gates["full"] = it }
        val held = async(Dispatchers.Default) { small.execute(model, command("x", Hold("full"))) }
        while (small.activeLanes == 0) yield()
        runCatching { small.execute(model, command("x", Add(1))) }.exceptionOrNull()
            .assert().isInstanceOf(ExecutorBusyException::class.java)
        gate.complete(Unit)
        held.await()
    }

    @Test
    fun `the node's in-flight bound refuses a command of any aggregate beyond it`(): Unit = runBlocking {
        val limit = InFlightLimit(max = 1)
        val first = Executor(Kernel(InMemoryEventLog()), limit = limit)
        val second = Executor(Kernel(InMemoryEventLog()), limit = limit)
        val gate = CompletableDeferred<Unit>().also { gates["node"] = it }
        val held = async(Dispatchers.Default) { first.execute(model, command("p", Hold("node"))) }
        withTimeout(TIMEOUT_MS) { holding.computeIfAbsent("node") { CompletableDeferred() }.await() }
        limit.inFlight.assert().isEqualTo(1)
        // Another aggregate, another context's executor: the node's bound is shared.
        val busy = runCatching { second.execute(model, command("q", Add(1))) }.exceptionOrNull()
        busy.assert().isInstanceOf(ExecutorBusyException::class.java)
        (busy as ExecutorBusyException).node.assert().isTrue()
        busy.message.assert().isEqualTo("The node already has 1 commands in flight; retry later.")
        gate.complete(Unit)
        held.await().assert().isInstanceOf(CommandOutcome.Committed::class.java)
        limit.inFlight.assert().isEqualTo(0)
        second.execute(model, command("q", Add(1))).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        limit.inFlight.assert().isEqualTo(0)
    }

    @Test
    fun `a full lane gives its place in the node's bound back`(): Unit = runBlocking {
        val limit = InFlightLimit(max = 4)
        val small = Executor(Kernel(InMemoryEventLog()), laneCapacity = 1, limit = limit)
        val gate = CompletableDeferred<Unit>().also { gates["lane"] = it }
        val held = async(Dispatchers.Default) { small.execute(model, command("l", Hold("lane"))) }
        withTimeout(TIMEOUT_MS) { holding.computeIfAbsent("lane") { CompletableDeferred() }.await() }
        val busy = runCatching { small.execute(model, command("l", Add(1))) }.exceptionOrNull()
        (busy as ExecutorBusyException).node.assert().isFalse()
        limit.inFlight.assert().isEqualTo(1)
        gate.complete(Unit)
        held.await()
        limit.inFlight.assert().isEqualTo(0)
    }

    @Test
    fun `a command whose wait times out while it queues is withdrawn and never runs`(): Unit = runBlocking {
        val now = AtomicLong(1_000)
        val limit = InFlightLimit()
        val timed = Executor(Kernel(InMemoryEventLog()), limit = limit, clock = clockOf { now.get() })
        val gate = CompletableDeferred<Unit>().also { gates["wd"] = it }
        val held = async(Dispatchers.Default) { timed.execute(model, command("w", Hold("wd"))) }
        withTimeout(TIMEOUT_MS) { holding.computeIfAbsent("wd") { CompletableDeferred() }.await() }
        val wait = WaitContext.of("wait-1", Origin("s", "n"), emptyList(), deadline = 1_050)
        val queued = command("w", Add(5))
        val withdrawn = runCatching { timed.execute(model, queued, wait) }.exceptionOrNull()
        withdrawn.assert().isInstanceOf(CommandWithdrawnException::class.java)
        (withdrawn as CommandWithdrawnException).commandId.assert().isEqualTo(queued.id)
        gate.complete(Unit)
        held.await().assert().isInstanceOf(CommandOutcome.Committed::class.java)
        limit.inFlight.assert().isEqualTo(0)
        timed.activeLanes.assert().isEqualTo(0)
        // The withdrawn command never ran: the next one is at version 2, after the held one alone.
        val later = WaitContext.of("wait-3", Origin("s", "n"), emptyList(), deadline = 10_000)
        val next = timed.execute(model, command("w", Add(1)), later)
        (next as CommandOutcome.Committed).stream.version.assert().isEqualTo(2)
    }

    @Test
    fun `a command whose lane is free runs even past its wait's deadline`(): Unit = runBlocking {
        val timed = Executor(Kernel(InMemoryEventLog()), clock = clockOf { 5_000 })
        val wait = WaitContext.of("wait-2", Origin("s", "n"), emptyList(), deadline = 1_000)
        timed.execute(model, command("free", Add(1)), wait).assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    @Test
    fun `an in-flight bound takes at least one command`() {
        runCatching { InFlightLimit(0) }.exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `close refuses new commands and waits for those in flight`(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>().also { gates["close"] = it }
        val held = async(Dispatchers.Default) { executor.execute(model, command("y", Hold("close"))) }
        while (executor.activeLanes == 0) yield()
        val closing = async(Dispatchers.Default) { executor.close(TIMEOUT_MS.milliseconds) }
        while (runCatching { executor.execute(model, command("z", Add(1))) }.isSuccess) yield()
        runCatching { executor.execute(model, command("z", Add(1))) }.exceptionOrNull()
            .assert().isInstanceOf(ExecutorClosedException::class.java)
        closing.isCompleted.assert().isFalse()
        gate.complete(Unit)
        held.await().assert().isInstanceOf(CommandOutcome.Committed::class.java)
        withTimeout(TIMEOUT_MS) { closing.await() }
    }

    @Test
    fun `close gives up waiting once its timeout passes`(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>().also { gates["stuck"] = it }
        val held = async(Dispatchers.Default) { executor.execute(model, command("stuck", Hold("stuck"))) }
        withTimeout(TIMEOUT_MS) { holding.computeIfAbsent("stuck") { CompletableDeferred() }.await() }
        executor.close(50.milliseconds).assert().isFalse()
        executor.commandsInFlight.assert().isEqualTo(1)
        gate.complete(Unit)
        held.await().assert().isInstanceOf(CommandOutcome.Committed::class.java)
        executor.close(TIMEOUT_MS.milliseconds).assert().isTrue()
    }

    /** Records the size of each appendAll. */
    private class BatchLog(private val delegate: EventLog = InMemoryEventLog()) : EventLog by delegate {
        val batches = CopyOnWriteArrayList<Int>()

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
            batches += streams.size
            return delegate.appendAll(streams)
        }
    }

    /** [count] Push commands of aggregate [id] queued behind a held command, then released: their outcomes. */
    private suspend fun CoroutineScope.queuedBehindHold(
        executor: Executor,
        id: String,
        count: Int,
    ): List<CommandOutcome> {
        val gate = CompletableDeferred<Unit>().also { gates[id] = it }
        val held = async(Dispatchers.Default) { executor.execute(model, command(id, Hold(id))) }
        withTimeout(TIMEOUT_MS) { holding.computeIfAbsent(id) { CompletableDeferred() }.await() }
        val queued = (1..count).map { amount ->
            async(Dispatchers.Default) { executor.execute(model, command(id, Push(amount))) }
        }
        waitQueued(executor, id, count)
        gate.complete(Unit)
        held.await().assert().isInstanceOf(CommandOutcome.Committed::class.java)
        return queued.awaitAll()
    }

    /** Waits until at least [count] commands are queued in [id]'s lane behind the active batch. */
    private suspend fun waitQueued(executor: Executor, id: String, count: Int) {
        val ref = model.type.ref("t", id)
        withTimeout(TIMEOUT_MS) { while (executor.queuedIn(ref) < count) yield() }
    }

    @Test
    fun `a hot aggregate's queued commands commit in batches, in order`(): Unit = runBlocking {
        val log = BatchLog()
        val states = LruStateCache(capacity = 16)
        val batching = Executor(Kernel(log, states = states), maxBatch = 4)
        val outcomes = queuedBehindHold(batching, "hot", 10)
        val versions = outcomes.map { (it as CommandOutcome.Committed).stream.version }
        versions.sorted().assert().isEqualTo((2..11).toList())
        log.batches.assert().isNotEmpty()
        log.batches.all { it in 2..4 }.assert().isTrue()
        (states.take(model.type.ref("t", "hot"))!!.state as Counter).total.assert().isEqualTo((1..10).sum())
        batching.activeLanes.assert().isEqualTo(0)
        batching.commandsInFlight.assert().isEqualTo(0)
    }

    @Test
    fun `a queued command that fails fails its own caller, and the others commit`(): Unit = runBlocking {
        val id = "fails"
        val batching = Executor(Kernel(InMemoryEventLog(), states = LruStateCache(capacity = 16)), maxBatch = 4)
        val gate = CompletableDeferred<Unit>().also { gates[id] = it }
        val held = async(Dispatchers.Default) { batching.execute(model, command(id, Hold(id))) }
        withTimeout(TIMEOUT_MS) { holding.computeIfAbsent(id) { CompletableDeferred() }.await() }
        val before = async(Dispatchers.Default) { batching.execute(model, command(id, Push(1))) }
        waitQueued(batching, id, 1)
        val failing = async(Dispatchers.Default) { runCatching { batching.execute(model, command(id, Fail("x"))) } }
        waitQueued(batching, id, 2)
        val after = async(Dispatchers.Default) { batching.execute(model, command(id, Push(2))) }
        waitQueued(batching, id, 3)
        gate.complete(Unit)
        held.await()
        (before.await() as CommandOutcome.Committed).stream.version.assert().isEqualTo(2)
        failing.await().exceptionOrNull()?.message.assert().isEqualTo("failed x")
        (after.await() as CommandOutcome.Committed).stream.version.assert().isEqualTo(3)
        batching.activeLanes.assert().isEqualTo(0)
    }

    @Test
    fun `a batch takes at least one command`() {
        runCatching { Executor(Kernel(InMemoryEventLog()), maxBatch = 0) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
    }

    /** A trace named [name], current on the thread while a coroutine that carries it runs, as a tracer's is. */
    private class Trace(val name: String) : TraceContext(), ThreadContextElement<String?> {
        override val fields: Map<String, String> = mapOf("traceparent" to name)

        override fun updateThreadContext(context: CoroutineContext): String? = current.get().also { current.set(name) }

        override fun restoreThreadContext(context: CoroutineContext, oldState: String?) = current.set(oldState)

        companion object {
            val current = ThreadLocal<String?>()
        }
    }

    @Test
    fun `a batch observes each queued command's execution in its own caller's trace`(): Unit = runBlocking {
        val id = "traced"
        val started = CopyOnWriteArrayList<String>()
        val observer = object : Observer {
            override fun executing(command: Command<*>, commandType: String): Observation {
                started += "${command.body} in ${Trace.current.get()}"
                return Observation.NONE
            }
        }
        val log = BatchLog()
        val batching = Executor(Kernel(log, states = LruStateCache(capacity = 16), observer = observer), maxBatch = 4)
        val gate = CompletableDeferred<Unit>().also { gates[id] = it }
        val held = async(Dispatchers.Default + Trace("holder")) { batching.execute(model, command(id, Hold(id))) }
        withTimeout(TIMEOUT_MS) { holding.computeIfAbsent(id) { CompletableDeferred() }.await() }
        val pushes = (1..2).map { amount ->
            async(Dispatchers.Default + Trace("caller-$amount")) { batching.execute(model, command(id, Push(amount))) }
                .also { waitQueued(batching, id, amount) }
        }
        gate.complete(Unit)
        held.await()
        pushes.awaitAll()
        // The second Push is decided in the first's coroutine, the batch's: its execution is still its caller's.
        log.batches.assert().containsExactly(2)
        started.assert().containsExactly(
            "Hold(gate=traced) in holder",
            "Push(amount=1) in caller-1",
            "Push(amount=2) in caller-2",
        )
    }

    @Test
    fun `a batch of one runs each command alone`(): Unit = runBlocking {
        val log = BatchLog()
        val alone = Executor(Kernel(log, states = LruStateCache(capacity = 16)), maxBatch = 1)
        queuedBehindHold(alone, "one", 5).map { (it as CommandOutcome.Committed).stream.version }.sorted()
            .assert().isEqualTo((2..6).toList())
        log.batches.assert().isEmpty()
    }

    @Test
    fun `a queued command whose caller is cancelled leaves the lane to the others`(): Unit = runBlocking {
        val id = "cancel"
        val gate = CompletableDeferred<Unit>().also { gates[id] = it }
        val held = async(Dispatchers.Default) { executor.execute(model, command(id, Hold(id))) }
        withTimeout(TIMEOUT_MS) { holding.computeIfAbsent(id) { CompletableDeferred() }.await() }
        val cancelled = async(Dispatchers.Default) { executor.execute(model, command(id, Push(100))) }
        val kept = async(Dispatchers.Default) { executor.execute(model, command(id, Push(1))) }
        waitQueued(executor, id, 2)
        cancelled.cancelAndJoin()
        gate.complete(Unit)
        held.await()
        (withTimeout(TIMEOUT_MS) { kept.await() } as CommandOutcome.Committed).stream.version.assert().isEqualTo(2)
        executor.activeLanes.assert().isEqualTo(0)
        (cache.take(model.type.ref("t", id))!!.state as Counter).total.assert().isEqualTo(1)
    }

    @Test
    fun `a batched command whose caller is cancelled does not stall the lane`(): Unit = runBlocking {
        val id = "batched"
        val batching = Executor(Kernel(InMemoryEventLog(), states = LruStateCache(capacity = 16)), maxBatch = 4)
        val first = CompletableDeferred<Unit>().also { gates["$id-0"] = it }
        val io = CompletableDeferred<Unit>().also { gates["$id-1"] = it }
        val held = async(Dispatchers.Default) { batching.execute(model, command(id, Hold("$id-0"))) }
        withTimeout(TIMEOUT_MS) { holding.computeIfAbsent("$id-0") { CompletableDeferred() }.await() }
        // Queued behind "held", then taken as one batch: its first command does I/O, so the others come back Again.
        val leading = async(Dispatchers.Default) { batching.execute(model, command(id, Hold("$id-1"))) }
        waitQueued(batching, id, 1)
        val cancelled = async(Dispatchers.Default) { batching.execute(model, command(id, Push(100))) }
        waitQueued(batching, id, 2)
        val kept = async(Dispatchers.Default) { batching.execute(model, command(id, Push(1))) }
        waitQueued(batching, id, 3)
        first.complete(Unit)
        held.await()
        withTimeout(TIMEOUT_MS) { holding.computeIfAbsent("$id-1") { CompletableDeferred() }.await() }
        // The batch [leading, cancelled, kept] runs: "cancelled" is no longer queued when its caller goes.
        cancelled.cancelAndJoin()
        io.complete(Unit)
        (leading.await() as CommandOutcome.Committed).stream.version.assert().isEqualTo(2)
        (withTimeout(TIMEOUT_MS) { kept.await() } as CommandOutcome.Committed).stream.version.assert().isEqualTo(3)
        batching.activeLanes.assert().isEqualTo(0)
        batching.commandsInFlight.assert().isEqualTo(0)
    }

    @Test
    fun `lanes empty whichever commands are cancelled, wherever they are`(): Unit = runBlocking {
        repeat(SEEDS) { seed ->
            val random = Random(seed)
            val batching = Executor(
                Kernel(InMemoryEventLog(), states = LruStateCache(capacity = 16)),
                maxBatch = random.nextInt(2, 9),
            )
            val callers = (1..COMMANDS).map { n ->
                val body: Any = if (random.nextInt(3) == 0) Sleep(random.nextLong(0, 3)) else Push(n)
                val id = "p-${random.nextInt(AGGREGATES)}"
                async(Dispatchers.Default) { runCatching { batching.execute(model, command(id, body)) } }
            }
            callers.filter { random.nextInt(3) == 0 }.forEach { caller ->
                val after = random.nextLong(0, 5)
                launch(Dispatchers.Default) {
                    delay(after)
                    caller.cancel()
                }
            }
            withTimeout(TIMEOUT_MS) {
                callers.forEach { it.join() }
                while (batching.commandsInFlight > 0) yield()
            }
            batching.activeLanes.assert().isEqualTo(0)
            batching.close(TIMEOUT_MS.milliseconds).assert().isTrue()
        }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val SEEDS = 50
        const val COMMANDS = 200
        const val AGGREGATES = 4
    }
}
