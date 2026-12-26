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

package me.ahoo.wow.runtime.sink

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.AttemptSlot
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.subscription.EntryHandling
import me.ahoo.wow.runtime.subscription.LogSource
import me.ahoo.wow.runtime.subscription.PartitionPause
import me.ahoo.wow.runtime.subscription.PartitionThrottles
import me.ahoo.wow.runtime.subscription.RecordBudget
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.RunEntry
import me.ahoo.wow.runtime.subscription.RunHandled
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.subscription.SourcedEntry
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.SystemicFailureOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.read.StateMasks
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * The bytes a sink's records hold are bounded, not only their count (#10807): a state is built once there is room for
 * it, whatever the batch size and the in-flight bound say, and everything is written in the end.
 *
 * Every record of a test weighs the same, unless it says otherwise, so a budget of sixteen of them lets sixteen be
 * built, exactly.
 */
class SinkHeldBytesTest {
    data class Fill(val text: String)

    data class Filled(val text: String)

    class Box {
        var text: String = ""
    }

    private val type = AggregateType("shop", "box")
    private val model: AggregateModel<Box> = aggregate<Box>("shop", "box") {
        initial { Box() }
        decide<Fill>(Creation.ALLOWED) { _, body -> Decision.events(Filled(body.text)) }
        evolve<Filled> { text = it.text }
        retired(RETIRED)
    }
    private val codec = EventCodec()
    private val log = InMemoryEventLog(1)
    private val kernel = Kernel(log, codec = codec)
    private val views = SharedStates(codec, mapOf(NAME to setOf(type)))
    private val executor = Executor(kernel, views = views)
    private val commands = AtomicInteger()
    private val ledger = InMemoryFailureLedger()

    /** Each entry the tail handed to the worker, once it took it: it takes an entry inline. */
    private val taken = AtomicInteger()
    private val watched = object : EventLog by log {
        override fun tail(partition: Int, after: Long?): Flow<LogEntry> = log.tail(partition, after).transform {
            emit(it)
            taken.incrementAndGet()
        }
    }

    /** How many states were built: a mask that changes nothing sees each once, and proves nothing beforehand. */
    private val built = AtomicInteger()

    /** The states built and not written yet, and the most there were at once. */
    private val held = AtomicInteger()
    private val mostHeld = AtomicInteger()

    /** The text of a state that cannot be built, while there is one. */
    @Volatile
    private var unbuildable: String? = null
    private val counting = masks { state ->
        check(state["text"].asString() != unbuildable) { "The state cannot be masked." }
        built.incrementAndGet()
        mostHeld.accumulateAndGet(held.incrementAndGet(), ::maxOf)
        null
    }

    /** Masks of states alone. */
    private fun masks(ofState: (JsonNode) -> JsonNode?): StateMasks = object : StateMasks {
        override fun stateMaskOf(type: AggregateType, revealsDisplay: Boolean): (JsonNode) -> JsonNode? = ofState

        override fun eventMaskOf(
            type: AggregateType,
            event: String,
            revealsDisplay: Boolean,
        ): ((JsonNode) -> JsonNode?)? = null
    }

    /** A sink whose writes wait until [open]. */
    private inner class Gated(
        override val maxBatch: Int,
        override val minWriteInterval: Duration = Duration.ZERO,
    ) : Sink {
        val open = CompletableDeferred<Unit>()

        /** What each write was handed, whether it returned or still waits. */
        val handed = CopyOnWriteArrayList<List<StateEventRecord>>()
        val writes = CopyOnWriteArrayList<List<StateEventRecord>>()
        val written: List<StateEventRecord> get() = writes.flatten()

        override suspend fun write(records: List<StateEventRecord>) {
            handed.add(records)
            open.await()
            held.addAndGet(-records.size)
            writes += records
        }
    }

    /** A sink that writes no more than [allowed] records, all its writes together: a write past it waits for more. */
    private class Metered : Sink {
        val allowed = MutableStateFlow(0)
        val written = CopyOnWriteArrayList<StateEventRecord>()
        override val maxBatch: Int get() = 1000

        override suspend fun write(records: List<StateEventRecord>) {
            allowed.first { written.size + records.size <= it }
            written.addAll(records)
        }
    }

    private fun subscriptionOf(
        sink: Sink,
        budget: RecordBudget?,
        masks: StateMasks = counting,
        includeState: Boolean = true,
    ) = SinkSubscription(
        NAME,
        type,
        sink,
        SharedStateReader(NAME, listOf(model), kernel, codec, views),
        includeState = includeState,
        masks = RecordMasks(masks, type, revealsDisplay = true),
        budget = budget,
    )

    private var started: SubscriptionRuntime? = null

    private suspend fun start(sink: SinkSubscription, options: SubscriptionOptions): SubscriptionRuntime =
        SubscriptionRuntime(
            testGroup("group"),
            watched,
            InMemoryCheckpointStore(),
            ledger,
            listOf(sink.subscription),
            options,
        ).also {
            started = it
            it.start(setOf(0))
        }

    @AfterEach
    fun stop(): Unit = runBlocking { started?.stop() }

    /** Commits [text] to box [id]: a stream of one event. */
    private suspend fun commit(id: String, text: String = TEXT): EventStreamRecord {
        val n = commands.incrementAndGet()
        val command = Command("c-$n", "r-$n", type.ref("t", id), Fill(text))
        return (executor.execute(model, command) as CommandOutcome.Committed).stream
    }

    /** Appends to box [id] a stream of each of [events], its versions from 1 on. */
    private suspend fun append(id: String, vararg events: EventRecord) = events.forEachIndexed { index, event ->
        val version = index + 1
        val stream = EventStreamRecord(
            ref = type.ref("t", id),
            version = version,
            commandId = "c-$id-$version",
            requestId = "r-$id-$version",
            commandType = "shop.box.Fill",
            commitTime = version.toLong(),
            events = listOf(event),
            scope = Scope.NONE,
        )
        log.append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    private fun filled(text: String = TEXT) = EventRecord("shop.box.Filled", 1, """{"text":"$text"}""")

    /** One commit each to [count] boxes, their records of one weight. */
    private suspend fun commitEach(count: Int) = repeat(count) { commit("b-${10 + it}") }

    /** What the record [sink] builds of [stream] weighs, [imported] or not, as a grant with room for all is told it. */
    private suspend fun weightOf(sink: SinkSubscription, stream: EventStreamRecord, imported: Boolean = false): Long {
        val entry = sink.subscription.decoder.decode(stream, log.positionOf(stream.ref, stream.version), null)
        return checkNotNull(RecordBudget { Long.MAX_VALUE }.tryEnter()).use { grant ->
            withContext(grant) { sink.recordOf(entry.copy(imported = imported)) }
            grant.bytes
        }
    }

    /** What a record of [text] weighs, by that of a first commit of box [id], built apart from what is counted. */
    private suspend fun recordWeight(id: String = "b-00", text: String = TEXT): Long =
        weightOf(subscriptionOf(Gated(1), null, masks { null }), commit(id, text)).also {
            it.assert().isGreaterThan(2L * text.length)
        }

    /**
     * Sixty boxes more, one commit each, in one partition, behind a sink that does not answer: how many states are
     * built and held, and how many attempts wait for room, by the sink's batch size and the in-flight bound. The last
     * rows are the bound there was: every entry in flight holds its state.
     */
    @Test
    fun `a sink that does not answer should hold no more bytes than its budget, and write every commit later`(): Unit =
        runBlocking {
            val weight = recordWeight()
            commitEach(BOXES)
            listOf(
                Row(maxBatch = 1000, maxInFlight = 20, bounded = true, built = 16, waiting = 4),
                Row(maxBatch = 2, maxInFlight = 20, bounded = true, built = 16, waiting = 4),
                Row(maxBatch = 2, maxInFlight = 40, bounded = true, built = 16, waiting = 24),
                Row(maxBatch = 1, maxInFlight = 20, bounded = true, built = 16, waiting = 4),
                Row(maxBatch = 1000, maxInFlight = 20, bounded = false, built = 20, waiting = 0),
                Row(maxBatch = 2, maxInFlight = 20, bounded = false, built = 20, waiting = 0),
                Row(maxBatch = 2, maxInFlight = 40, bounded = false, built = 40, waiting = 0),
            ).forEach { row ->
                built.set(0)
                val sink = Gated(row.maxBatch)
                val budget = RecordBudget { RecordBudget.SLOTS * weight }.takeIf { row.bounded }
                val runtime = start(subscriptionOf(sink, budget), testOptions(maxInFlight = row.maxInFlight))

                // Each entry in flight is built or waits for room: none is left that could build another.
                eventually { built.get() == row.built && (budget?.waiters ?: 0) == row.waiting }
                (row.built + row.waiting).assert().describedAs("$row").isEqualTo(row.maxInFlight)
                budget?.let { it.heldBytes.assert().describedAs("$row").isEqualTo(row.built * weight) }

                sink.open.complete(Unit)
                eventually { sink.written.size == BOXES + 1 && (budget?.heldBytes ?: 0L) == 0L }
                (budget?.waiters ?: 0).assert().describedAs("$row").isEqualTo(0)
                sink.written.map { it.ref.id }.toSet().assert().describedAs("$row").hasSize(BOXES + 1)
                runtime.stop()
            }
            ledger.list(ID).assert().isEmpty()
        }

    @Test
    fun `records each larger than the whole budget should all be written, no more than sixteen built at once`(): Unit =
        runBlocking {
            val weight = recordWeight()
            commitEach(BOXES)
            val sink = Gated(maxBatch = 1000)
            val budget = RecordBudget { weight / 4 }
            start(subscriptionOf(sink, budget), testOptions())
            // The first built take the whole budget and more, and every other entry waits: a lone one goes on.
            eventually { built.get() > 0 && built.get() + budget.waiters == BOXES + 1 }
            sink.open.complete(Unit)
            eventually { sink.written.size == BOXES + 1 && budget.heldBytes == 0L }
            sink.written.map { it.ref.id }.toSet().assert().hasSize(BOXES + 1)
            mostHeld.get().assert().isBetween(1, RecordBudget.SLOTS)
            budget.waiters.assert().isEqualTo(0)
            ledger.list(ID).assert().isEmpty()
        }

    /** Four records are the budget, and each is four slots: up to sixteen are built before the first is weighed. */
    @Test
    fun `records heavier than a slot should pass the budget in their first round alone`(): Unit = runBlocking {
        val weight = recordWeight()
        commitEach(BOXES)
        val budget = RecordBudget { ROOM * weight }
        val later = AtomicBoolean()
        val mostLater = AtomicLong()
        // What is held as a state is built, the slot of its own record among it.
        val watching = masks {
            if (later.get()) mostLater.accumulateAndGet(budget.heldBytes, ::maxOf)
            built.incrementAndGet()
            null
        }
        val sink = Metered()
        start(subscriptionOf(sink, budget, watching), testOptions())
        eventually { built.get() + budget.waiters == BOXES + 1 && budget.heldBytes == built.get() * weight }
        val first = built.get()
        first.assert().isBetween(ROOM, RecordBudget.SLOTS)

        // The first round written, the next one holds just what there is room for as it waits for its write.
        later.set(true)
        sink.allowed.value = first
        eventually {
            sink.written.isNotEmpty() && built.get() - sink.written.size == ROOM && budget.heldBytes == ROOM * weight
        }
        sink.allowed.value = Int.MAX_VALUE
        eventually { sink.written.size == BOXES + 1 && budget.heldBytes == 0L }
        mostLater.get().assert().isBetween(weight, ROOM * weight)
        budget.waiters.assert().isEqualTo(0)
        ledger.list(ID).assert().isEmpty()
    }

    /** Two heavy records are the budget, or some twenty light ones, once a slot is as small as those again. */
    @Test
    fun `light records after a heavy one should take the whole budget again, none left waiting`(): Unit = runBlocking {
        val heavy = recordWeight("h-00", HEAVY)
        val light = recordWeight()
        val budget = RecordBudget { 2 * heavy }
        val sink = Metered().apply { allowed.value = 2 }
        start(subscriptionOf(sink, budget), testOptions())
        eventually { sink.written.size == 2 && budget.heldBytes == 0L }

        built.set(0)
        commitEach(BOXES)
        // No write returns, so nothing is given back, and only the slots growing smaller let more in: were they to stay
        // as large as the heavy record, a dozen light ones would fit.
        eventually { built.get() + budget.waiters == BOXES && budget.heldBytes == built.get() * light }
        built.get().assert().isGreaterThan(RecordBudget.SLOTS)
        budget.heldBytes.assert().isLessThanOrEqualTo(budget.limit)

        sink.allowed.value = Int.MAX_VALUE
        eventually { sink.written.size == BOXES + 2 && budget.heldBytes == 0L }
        budget.waiters.assert().isEqualTo(0)
        ledger.list(ID).assert().isEmpty()
    }

    /** The run ends where its records fill the budget, and what it left is the next run, not an entry handled alone. */
    @Test
    fun `one aggregate's backlog should be written in runs of what there is room for, in version order`(): Unit =
        runBlocking {
            val weight = recordWeight("hot")
            repeat(COMMITS - 1) { commit("hot") }
            val sink = Gated(maxBatch = 1000)
            val budget = RecordBudget { ROOM * weight }
            start(subscriptionOf(sink, budget), testOptions())
            // Everything waits in the lane before the first write returns.
            eventually { taken.get() == COMMITS }
            sink.open.complete(Unit)
            eventually { sink.written.size == COMMITS && budget.heldBytes == 0L }

            val runs = sink.writes.map { write -> write.map { it.version } }
            runs.flatten().assert().isEqualTo((1..COMMITS).toList())
            runs.first().size.assert().isBetween(1, ROOM)
            // Were the entry a run had no room for handled alone, a write of one record would follow each full one.
            runs.drop(1).dropLast(1).assert().isNotEmpty().allMatch { it.size == ROOM }
            built.get().assert().isEqualTo(COMMITS)
        }

    @Test
    fun `an entry whose record cannot be built should hold nothing once it is parked, those before it written`(): Unit =
        runBlocking {
            val weight = recordWeight()
            commit("bad")
            commit("bad", BROKEN)
            commit("bad")
            commit("good")
            unbuildable = BROKEN
            val sink = Gated(maxBatch = 1000).apply { open.complete(Unit) }
            val budget = RecordBudget { RecordBudget.SLOTS * weight }
            start(subscriptionOf(sink, budget), testOptions(maxAttempts = 1))
            eventually { ledger.parked(ID, type.ref("t", "bad"))?.fromVersion == 2 }
            eventually { sink.written.size == 3 && budget.heldBytes == 0L }
            sink.written.map { "${it.ref.id}@${it.version}" }.assert()
                .containsExactlyInAnyOrder("b-00@1", "bad@1", "good@1")
        }

    /** Sixteen records are the budget: a paced sink's write starts with them, no interval waited for. */
    @Test
    fun `a paced sink should write once its records leave no room for another, however far from a full batch`(): Unit =
        runBlocking {
            val weight = recordWeight()
            commitEach(BOXES)
            val sink = Gated(maxBatch = 1000, minWriteInterval = 5.minutes).apply { open.complete(Unit) }
            val budget = RecordBudget { RecordBudget.SLOTS * weight }
            val patient = testOptions(stopTimeout = 100.milliseconds).copyWith(retry = RetryPolicy(timeout = 1.days))
            start(subscriptionOf(sink, budget), patient)
            // Only fewer than fill the budget may be left to the interval, which this test does not wait for: how many
            // one early write carries is SinkWritesPacingTest's.
            eventually { sink.written.size > BOXES + 1 - RecordBudget.SLOTS }
        }

    /**
     * The handling of entries as a worker's lanes run it, in the test's own thread, so every step of it is certain: no
     * probe of a paused partition comes within a test.
     */
    private inner class Lanes(sink: Sink, budget: RecordBudget, options: SubscriptionOptions = testOptions()) {
        val pause = PartitionPause(
            testGroup("group"),
            NAME,
            0,
            SystemicFailureOptions(initialBackoff = 1.days, maxBackoff = 1.days),
            Clock.systemUTC(),
        )
        private val throttles = PartitionThrottles(
            testGroup("group"),
            NAME,
            0,
            options.maxInFlight,
            options.backpressure,
            Clock.systemUTC(),
        )
        private val subscription = subscriptionOf(sink, budget).subscription
        val handling = EntryHandling(
            testGroup("group"),
            subscription,
            0,
            LogSource(log),
            options,
            options.retry,
            RuntimeFailures.DEFAULT,
            pause,
            throttles,
            Observer.NONE,
            Random(0),
            0L,
        )

        suspend fun entriesOf(id: String): List<SourcedEntry> = log.read(type.ref("t", id)).toList().map { stream ->
            SourcedEntry(checkNotNull(log.positionOf(stream.ref, stream.version)), stream, null)
        }

        suspend fun entryOf(id: String): SourcedEntry = entriesOf(id).first()

        /** Handles every commit of box [id] as one run. */
        suspend fun run(id: String): RunHandled {
            val entries = entriesOf(id)
            val run = entries.map { RunEntry(handling.decode(it), EmptyCoroutineContext) }
            return handling.attemptRun(entries.first(), AttemptSlot()) { checkNotNull(subscription.runHandler)(run) }
        }
    }

    @Test
    fun `a commit without a record should hold nothing while the others of its run wait for their write`(): Unit =
        runBlocking {
            val weight = recordWeight()
            append("mixed", filled(), EventRecord(RETIRED, 1, "{}"), filled())
            val sink = Gated(maxBatch = 1000)
            val budget = RecordBudget { RecordBudget.SLOTS * weight }
            val run = async { Lanes(sink, budget).run("mixed") }
            eventually { sink.handed.isNotEmpty() }
            sink.handed.single().map { it.version }.assert().containsExactly(1, 3)
            // The write has not returned, so this is what the run holds: two records, and no slot of the one between.
            run.isCompleted.assert().isFalse()
            budget.heldBytes.assert().isEqualTo(2 * weight)

            sink.open.complete(Unit)
            val handled = run.await()
            handled.done.assert().isEqualTo(3)
            handled.failure.assert().isNull()
            budget.heldBytes.assert().isEqualTo(0)
        }

    @Test
    fun `a record that cannot be built should hold nothing while those before it wait for their write`(): Unit =
        runBlocking {
            val weight = recordWeight()
            append("bad", filled(), filled(), filled(BROKEN))
            unbuildable = BROKEN
            val sink = Gated(maxBatch = 1000)
            val budget = RecordBudget { RecordBudget.SLOTS * weight }
            val run = async { Lanes(sink, budget).run("bad") }
            eventually { sink.handed.isNotEmpty() }
            sink.handed.single().map { it.version }.assert().containsExactly(1, 2)
            run.isCompleted.assert().isFalse()
            budget.heldBytes.assert().isEqualTo(2 * weight)

            sink.open.complete(Unit)
            val handled = run.await()
            handled.done.assert().isEqualTo(2)
            handled.failure!!.message.assert().contains("cannot be masked")
            budget.heldBytes.assert().isEqualTo(0)
        }

    @Test
    fun `entries that waited for room as their partition paused should build nothing until it runs again`(): Unit =
        runBlocking {
            val weight = recordWeight()
            commitEach(3)
            built.set(0)
            val sink = Gated(maxBatch = 1).apply { open.complete(Unit) }
            val budget = RecordBudget(slots = 1) { weight }
            val lanes = Lanes(sink, budget)
            val holding = checkNotNull(budget.tryEnter())
            val handled = listOf("b-10", "b-11", "b-12").map { lanes.entryOf(it) }.map {
                async(start = CoroutineStart.UNDISPATCHED) { lanes.handling.handle(it, AttemptSlot()) }
            }
            budget.waiters.assert().isEqualTo(3)
            lanes.pause.failed(type.ref("t", "other"), FailureClass.SYSTEMIC, IllegalStateException("down"), false)
            holding.close()
            repeat(STEPS) { yield() }
            // Each was handed the room in turn, and passed it on: all wait behind the pause, holding nothing.
            built.get().assert().isEqualTo(0)
            budget.waiters.assert().isEqualTo(0)
            budget.heldBytes.assert().isEqualTo(0)

            lanes.pause.succeeded(type.ref("t", "other"))
            handled.awaitAll().assert().allMatch { it.isSuccess }
            built.get().assert().isEqualTo(3)
            sink.written.map { it.ref.id }.assert().containsExactlyInAnyOrder("b-10", "b-11", "b-12")
            budget.heldBytes.assert().isEqualTo(0)
        }

    @Test
    fun `waiting for room longer than the handler's timeout should fail no attempt`(): Unit = runBlocking {
        val weight = recordWeight()
        commit("b-10")
        built.set(0)
        val sink = Gated(maxBatch = 1).apply { open.complete(Unit) }
        val budget = RecordBudget(slots = 1) { weight }
        val lanes = Lanes(sink, budget, testOptions(maxAttempts = 1))
        val holding = checkNotNull(budget.tryEnter())
        val slot = AttemptSlot()
        val entry = lanes.entryOf("b-10")
        val handled = async(start = CoroutineStart.UNDISPATCHED) { lanes.handling.handle(entry, slot) }
        budget.waiters.assert().isEqualTo(1)
        // A day later by the watch's clock: no attempt runs, so there is none to time out.
        slot.running.assert().isFalse()
        checkNotNull(lanes.handling.watch).sweep(listOf(slot), System.nanoTime() + 1.days.inWholeNanoseconds)
        holding.close()
        handled.await().isSuccess.assert().isTrue()
        sink.written.map { it.ref.id }.assert().containsExactly("b-10")
        budget.heldBytes.assert().isEqualTo(0)
    }

    /** The lengths of the texts at hand, twice for a value held as text, eight times for one held as a tree. */
    @Test
    fun `a record should weigh its state and events as it holds them, as text or as trees`(): Unit = runBlocking {
        val stream = commit("b-10")
        val sink = Gated(1)
        val state = """{"text":"$TEXT"}""".length.toLong()
        val event = stream.events.single().body.length.toLong()
        val masking = masks { (it as ObjectNode).put("text", "***") }
        weightOf(subscriptionOf(sink, null), stream).assert().isEqualTo(1_024 + 2 * state + 2 * event)
        weightOf(subscriptionOf(sink, null, masking), stream).assert().isEqualTo(1_024 + 8 * state + 2 * event)
        weightOf(subscriptionOf(sink, null), stream, imported = true).assert()
            .isEqualTo(1_024 + 2 * state + 8 * event)
        weightOf(subscriptionOf(sink, null, includeState = false), stream).assert().isEqualTo(1_024 + 2 * event)
    }

    private data class Row(
        val maxBatch: Int,
        val maxInFlight: Int,
        val bounded: Boolean,
        val built: Int,
        val waiting: Int,
    )

    private companion object {
        const val NAME = "held-sink"
        val ID = SubscriptionId("shop", NAME)
        val TEXT = "x".repeat(200)
        val BROKEN = "y".repeat(200)
        val HEAVY = "x".repeat(5_000)

        /** An event the model no longer has. */
        const val RETIRED = "shop.box.Labelled"
        const val BOXES = 60
        const val COMMITS = 30
        const val ROOM = 4
        const val STEPS = 50
    }
}
