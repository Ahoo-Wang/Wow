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

package me.ahoo.wow.runtime.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.NonContiguousHistoryException
import me.ahoo.wow.kernel.ReplayLimitExceededException
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** [KernelStateReads] and [StateReads.NONE] for what they do not serve. */
class KernelStateReadsTest {
    class Cart {
        var items = 0
    }

    data class ItemAdded(val quantity: Int)

    private val cartModel = aggregate<Cart>(CONTEXT, "cart") {
        initial { Cart() }
        evolve<ItemAdded> { items += it.quantity }
    }
    private val log = InMemoryEventLog(partitions = 1)
    private val snapshots = InMemorySnapshotStore()
    private val registry = ModelRegistry(listOf(cartModel))
    private val reads = KernelStateReads(
        registry,
        mapOf(CONTEXT to KernelStateReads.ContextReads(Kernel(log), snapshots)),
    )
    private val cart = AggregateType(CONTEXT, "cart").ref("t", "c-1")

    @Test
    fun `an aggregate of a context or a type not served is not found`(): Unit = runBlocking {
        val otherContext = AggregateType("billing", "cart").ref("t", "c-1")
        val otherType = AggregateType(CONTEXT, "basket").ref("t", "c-1")
        listOf(otherContext, otherType).forEach { ref ->
            reads.latest(ref).assert().isNull()
            reads.at(ref, 1).assert().isNull()
            reads.at(ref, Instant.MAX).assert().isNull()
            reads.trace(ref, 1, 1, 1).assert().isEmpty()
        }
        // The context is served, the model is not: even with a snapshot of it.
        val partial = KernelStateReads(
            ModelRegistry(emptyList()),
            mapOf(CONTEXT to KernelStateReads.ContextReads(Kernel(InMemoryEventLog(partitions = 1)), snapshots)),
        )
        snapshots.save(EventCodec().snapshotOf(cartModel, cart, Cart(), 1, Scope.NONE, 1L, 1L, appendId = "append-1"))
        partial.latest(cart).assert().isNull()
        partial.at(cart, 1).assert().isNull()
        partial.at(cart, Instant.MAX).assert().isNull()
        partial.trace(cart, 1, 1, 1).assert().isEmpty()
        reads.latest(cart)!!.version.assert().isEqualTo(1)
    }

    @Test
    fun `a state at a version before 1 is not asked for`(): Unit = runBlocking {
        runCatching { reads.at(cart, 0) }.exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
        reads.at(cart, 1).assert().isNull()
    }

    @Test
    fun `NONE reads nothing`(): Unit = runBlocking {
        StateReads.NONE.latest(cart).assert().isNull()
        StateReads.NONE.at(cart, 1).assert().isNull()
        StateReads.NONE.at(cart, Instant.MAX).assert().isNull()
        StateReads.NONE.trace(cart, 1, 1, 1).assert().isEmpty()
    }

    @Test
    fun `the latest state keeps a decimal exact (D122)`(): Unit = runBlocking {
        val snapshot = EventCodec().snapshotOf(cartModel, cart, Cart(), 1, Scope.NONE, 1L, 1L, appendId = "append-1")
        snapshots.save(snapshot.copyWith(state = """{"items":1,"price":2.50}"""))
        val price = reads.latest(cart)!!.state["price"]
        price.decimalValue().assert().isEqualTo(BigDecimal("2.50"))
        price.decimalValue().scale().assert().isEqualTo(2)
    }

    @Test
    fun `the latest state is the snapshot, else the log before the first snapshot (D246)`(): Unit = runBlocking {
        reads.latest(cart).assert().isNull()
        addItems(2)
        // No snapshot yet: the latest state is the log replayed.
        reads.latest(cart)!!.let { read ->
            read.version.assert().isEqualTo(2)
            read.scope.assert().isEqualTo(Scope("alice", null))
            read.state["items"].asInt().assert().isEqualTo(3)
        }
        // Once a snapshot is written, it is the state read, even behind the log's head (D69).
        val cartOne = Cart().apply { items = 1 }
        snapshots.save(EventCodec().snapshotOf(cartModel, cart, cartOne, 1, Scope.NONE, 1L, 1L, appendId = "append-1"))
        reads.latest(cart)!!.let { read ->
            read.version.assert().isEqualTo(1)
            read.state["items"].asInt().assert().isEqualTo(1)
        }
    }

    @Test
    fun `a replayed state tells its first commit and its last, as a snapshot does (D348 ⑦)`(): Unit = runBlocking {
        addItems(3)
        // From version 1: the first stream's time and operator, and the one read's.
        val latest = reads.latest(cart)!!
        latest.firstEventTime.assert().isEqualTo(1000L)
        latest.firstOperator.assert().isEqualTo(Operator.of("op-1", "t"))
        latest.lastEventTime.assert().isEqualTo(3000L)
        latest.operator.assert().isEqualTo(Operator.of("op-3", "t"))
        val second = reads.at(cart, 2)!!
        second.lastEventTime.assert().isEqualTo(2000L)
        second.operator.assert().isEqualTo(Operator.of("op-2", "t"))
        reads.at(cart, 1)!!.firstOperator.assert().isEqualTo(Operator.of("op-1", "t"))
        // From a verified snapshot: its first commit's, and the stream read's; below its version, stream 1's.
        val first = Operator.of("creator", "t")
        snapshots.save(
            EventCodec().snapshotOf(
                cartModel,
                cart,
                Cart().apply { items = 3 },
                2,
                Scope("alice"),
                500L,
                2000L,
                appendId = "append-2",
                operator = Operator.of("op-2", "t"),
                firstOperator = first,
            ),
        )
        val replayed = reads.at(cart, 3)!!
        replayed.firstEventTime.assert().isEqualTo(500L)
        replayed.firstOperator.assert().isEqualTo(first)
        replayed.lastEventTime.assert().isEqualTo(3000L)
        replayed.operator.assert().isEqualTo(Operator.of("op-3", "t"))
        reads.at(cart, 1)!!.firstOperator.assert().isEqualTo(Operator.of("op-1", "t"))
        reads.latest(cart)!!.firstOperator.assert().isEqualTo(first)
    }

    /** A log that has lost its first stream: no read returns version 1. */
    private class FirstStreamLost(private val delegate: EventLog) : EventLog by delegate {
        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            delegate.read(ref, fromVersion, toVersion).filter { it.version != 1 }
    }

    @Test
    fun `a replayed state whose log no longer holds its first stream is refused, not given an invented first commit`():
        Unit = runBlocking {
        addItems(3)
        val lost = KernelStateReads(
            registry,
            mapOf(CONTEXT to KernelStateReads.ContextReads(Kernel(FirstStreamLost(log)), snapshots)),
        )
        // Without version 1 the history is not whole: every read of it fails, rather than folding [2, 3] or answering
        // that there is none.
        mapOf<String, suspend () -> Any?>(
            "the latest" to { lost.latest(cart) },
            "the latest at a minimum version" to { lost.latest(cart, 3) },
            "a version" to { lost.at(cart, 3) },
            "the lost version" to { lost.at(cart, 1) },
            "a time" to { lost.at(cart, Instant.MAX) },
            "a trace" to { lost.trace(cart, 1, 3, 10) },
            "a trace of the lost version" to { lost.trace(cart, 1, 1, 10) },
        ).forEach { (what, read) ->
            LoggedEvents.of<KernelStateReads>().use { logged ->
                val failure = runCatching { read() }.exceptionOrNull()
                failure.assert().describedAs(what).isInstanceOf(StateHistoryIncompleteException::class.java)
                failure!!.message.assert().describedAs(what)
                    .isEqualTo("The history of $cart is incomplete: version 1 is missing.")
                failure.cause.assert().describedAs(what).isInstanceOf(NonContiguousHistoryException::class.java)
                logged.messages.filter { "State read of $cart failed:" in it }.assert().describedAs(what).hasSize(1)
            }
        }
        // An aggregate with no commit is still not found.
        lost.latest(cart.type.ref("t", "none")).assert().isNull()
        // A verified snapshot at version 2 keeps the first commit: stream 1 is not needed.
        snapshots.save(
            EventCodec().snapshotOf(
                cartModel,
                cart,
                Cart().apply { items = 3 },
                2,
                Scope("alice"),
                7L,
                2000L,
                appendId = "append-2",
                operator = Operator.of("op-2", "t"),
            ),
        )
        lost.at(cart, 3)!!.firstEventTime.assert().isEqualTo(7L)
    }

    private fun waiting(
        wait: Duration,
        store: SnapshotStore = snapshots,
        timeSource: TimeSource = TimeSource.Monotonic,
    ) = KernelStateReads(
        registry,
        mapOf(CONTEXT to KernelStateReads.ContextReads(Kernel(log), store)),
        minVersionWait = wait,
        timeSource = timeSource,
    )

    @Test
    fun `a minimum version is read from the snapshot, else the snapshot caught up with the log (Q-13)`(): Unit =
        runBlocking {
            addItems(3)
            snapshots.save(
                EventCodec().snapshotOf(
                    cartModel,
                    cart,
                    Cart().apply { items = 3 },
                    2,
                    Scope("alice"),
                    1000L,
                    2000L,
                    appendId = "append-2",
                    operator = Operator.of("op-2", "t"),
                ),
            )
            reads.latest(cart)!!.version.assert().isEqualTo(2)
            reads.latest(cart, 2)!!.version.assert().isEqualTo(2)
            // The snapshot lags: the log's tail is replayed from it.
            reads.latest(cart, 3).let { read ->
                read!!.version.assert().isEqualTo(3)
                read.state["items"].asInt().assert().isEqualTo(6)
            }
            runCatching { reads.latest(cart, 0) }.exceptionOrNull().assert()
                .isInstanceOf(IllegalArgumentException::class.java)
            reads.latest(AggregateType("billing", "cart").ref("t", "c-1"), 1).assert().isNull()
        }

    @Test
    fun `a minimum version not committed yet is waited for, and past the wait the state read last answers`():
        Unit = runBlocking {
        addItems(1)
        // The entry checks its caller on this state before it tells the caller that version.
        waiting(30.milliseconds).latest(cart, 2)!!.let { last ->
            last.version.assert().isEqualTo(1)
            last.state["items"].asInt().assert().isEqualTo(1)
            last.scope.assert().isEqualTo(Scope("alice", null))
        }
        waiting(Duration.ZERO).latest(cart.type.ref("t", "none"), 1).assert().isNull()
        // Committed while the read waits: it is read.
        val loads = AtomicInteger()
        val counted = object : SnapshotStore by snapshots {
            override suspend fun load(ref: AggregateRef): SnapshotRecord? = snapshots.load(ref).also {
                loads.incrementAndGet()
            }
        }
        coroutineScope {
            val read = async { waiting(5.seconds, counted).latest(cart, 2) }
            // The read found version 1 and waits: it loads the snapshot again after each poll.
            eventually { loads.get() >= 2 }
            log.append(
                EventStreamRecord(
                    ref = cart,
                    version = 2,
                    commandId = "cmd-late",
                    requestId = "req-late",
                    commandType = "shop.cart.AddItem",
                    commitTime = 2000L,
                    events = listOf(EventCodec().encode(cartModel, ItemAdded(5))),
                    scope = Scope("alice", null),
                    appendId = "append-late",
                ),
            )
            read.await()!!.state["items"].asInt().assert().isEqualTo(6)
        }
        runCatching { KernelStateReads(registry, emptyMap(), minVersionWait = (-1).seconds) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
        StateReads.NONE.latest(cart, 1).assert().isNull()
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `waiting on a snapshot beyond its log warns once instead of once per poll (#7647)`(): Unit = runTest {
        // Case 1: snapshot exists, log holds none of its streams.
        val cartOne = Cart().apply { items = 1 }
        snapshots.save(EventCodec().snapshotOf(cartModel, cart, cartOne, 1, Scope.NONE, 1L, 1L, appendId = "append-1"))
        val emptyLogLoads = AtomicInteger()
        val countedEmpty = object : SnapshotStore by snapshots {
            override suspend fun load(ref: AggregateRef): SnapshotRecord? =
                snapshots.load(ref).also { emptyLogLoads.incrementAndGet() }
        }
        LoggedEvents.of<Kernel>().use { logged ->
            waiting(180.milliseconds, countedEmpty, testTimeSource).latest(cart, 2).assert().isNull()
            emptyLogLoads.get().assert().isEqualTo(5)
            logged.messages.filter { "beyond its log" in it }.assert().hasSize(1)
        }
        // Case 2: snapshot is ahead of the log's highest committed version (v2 snapshot, v1 in log).
        addItems(1)
        val cartTwo = Cart().apply { items = 2 }
        snapshots.save(EventCodec().snapshotOf(cartModel, cart, cartTwo, 2, Scope.NONE, 1L, 2L, appendId = "append-2"))
        val aheadLoads = AtomicInteger()
        val countedAhead = object : SnapshotStore by snapshots {
            override suspend fun load(ref: AggregateRef): SnapshotRecord? =
                snapshots.load(ref).also { aheadLoads.incrementAndGet() }
        }
        LoggedEvents.of<Kernel>().use { logged ->
            waiting(180.milliseconds, countedAhead, testTimeSource).latest(cart, 3)!!.version.assert().isEqualTo(1)
            aheadLoads.get().assert().isEqualTo(5)
            logged.messages.filter { "beyond its log" in it }.assert().hasSize(1)
        }
    }

    @Test
    fun `a catch-up replays the snapshot to the log's head once, under the gate and the bound, and never waits`():
        Unit = runBlocking {
        val gated = AtomicInteger()
        val counted = KernelStateReads(
            registry,
            mapOf(CONTEXT to KernelStateReads.ContextReads(Kernel(log), snapshots)),
            object : ReplayGate {
                override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T =
                    read().also { gated.incrementAndGet() }
            },
            maxReplay = 2,
            // A wait it took would outlast the test.
            minVersionWait = 1.hours,
        )
        addItems(3)
        // No snapshot to catch up from: its latest state is its log already; nothing is replayed.
        counted.caughtUp(cart).assert().isEqualTo(StateReads.CatchUp.NoSnapshot)
        gated.get().assert().isZero()
        fun cartSnap(items: Int, version: Int, time: Long) = EventCodec().snapshotOf(
            cartModel,
            cart,
            Cart().apply { this.items = items },
            version,
            Scope("alice"),
            1L,
            time,
            "append-$version",
            operator = Operator.of("op-$version", "t"),
        )
        snapshots.save(cartSnap(3, 2, 2000L))
        (counted.caughtUp(cart) as StateReads.CatchUp.Head).state.let { head ->
            head.version.assert().isEqualTo(3)
            head.state["items"].asInt().assert().isEqualTo(6)
            head.lastEventTime.assert().isEqualTo(3000L)
            head.firstEventTime.assert().isEqualTo(1L)
        }
        gated.get().assert().isEqualTo(1)
        // At the head already, it reads the head again; past the bound it is refused.
        snapshots.save(cartSnap(6, 3, 3000L))
        (counted.caughtUp(cart) as StateReads.CatchUp.Head).state.version.assert().isEqualTo(3)
        addItems(6, from = 4)
        (runCatching { counted.caughtUp(cart) }.exceptionOrNull() as StateReplayLimitException).limit
            .assert().isEqualTo(2)
        // A snapshot whose log holds none of its streams: the replay under the gate reaches Missing (never NoSnapshot).
        val unlogged = cart.type.ref("t", "c-2")
        val unloggedSnap = EventCodec().snapshotOf(
            cartModel,
            unlogged,
            Cart(),
            2,
            Scope.NONE,
            1L,
            2000L,
            appendId = "append-2",
        )
        snapshots.save(unloggedSnap)
        counted.caughtUp(unlogged).assert().isEqualTo(StateReads.CatchUp.Missing)
        gated.get().assert().isEqualTo(3)
        counted.caughtUp(AggregateType("billing", "cart").ref("t", "c-1")).assert()
            .isEqualTo(StateReads.CatchUp.NoSnapshot)
        counted.caughtUp(AggregateType(CONTEXT, "order").ref("t", "o-1")).assert()
            .isEqualTo(StateReads.CatchUp.NoSnapshot)
        StateReads.NONE.caughtUp(cart).assert().isEqualTo(StateReads.CatchUp.NoSnapshot)
    }

    @Test
    fun `every replay but the committed state's runs under the gate`(): Unit = runBlocking {
        val gated = mutableListOf<AggregateRef>()
        val refusing = KernelStateReads(
            registry,
            mapOf(CONTEXT to KernelStateReads.ContextReads(Kernel(log), snapshots)),
            object : ReplayGate {
                override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T {
                    gated += ref
                    throw IllegalStateException("busy")
                }
            },
        )
        addItems(1)
        // The latest state before the first snapshot, a state at a version or a time, and a trace (review R4-Q, Q-1).
        listOf<suspend () -> Any?>(
            { refusing.latest(cart) },
            { refusing.at(cart, 1) },
            { refusing.at(cart, Instant.MAX) },
            { refusing.trace(cart, 1, 1, 1) },
        ).forEach { read ->
            runCatching { read() }.exceptionOrNull()!!.message.assert().isEqualTo("busy")
        }
        gated.assert().containsExactly(cart, cart, cart, cart)
        // A snapshot is read without a replay.
        val cartOne = Cart().apply { items = 1 }
        snapshots.save(EventCodec().snapshotOf(cartModel, cart, cartOne, 1, Scope.NONE, 1L, 1L, appendId = "append-1"))
        refusing.latest(cart)!!.version.assert().isEqualTo(1)
        gated.assert().hasSize(4)
        ReplayGate.OPEN.toString().assert().isEqualTo("ReplayGate.OPEN")
    }

    @Test
    fun `a replay longer than the bound is refused`(): Unit = runBlocking {
        val bounded = KernelStateReads(
            registry,
            mapOf(CONTEXT to KernelStateReads.ContextReads(Kernel(log), snapshots)),
            maxReplay = 2,
        )
        addItems(4)
        listOf<suspend () -> Any?>(
            { bounded.latest(cart) },
            { bounded.at(cart, 4) },
            { bounded.at(cart, Instant.MAX) },
            { bounded.trace(cart, 4, 4, 1) },
        ).forEach { read ->
            val refused = runCatching { read() }.exceptionOrNull() as StateReplayLimitException
            refused.ref.assert().isEqualTo(cart)
            refused.limit.assert().isEqualTo(2)
            refused.cause.assert().isInstanceOf(ReplayLimitExceededException::class.java)
        }
        bounded.at(cart, 2)!!.version.assert().isEqualTo(2)
        bounded.trace(cart, 1, 4, 4).assert().hasSize(4)
        // Counted from the snapshot when it fits.
        snapshots.save(
            EventCodec().snapshotOf(
                cartModel,
                cart,
                Cart().apply { items = 3 },
                2,
                Scope("alice"),
                1000L,
                2000L,
                appendId = "append-2",
                operator = Operator.of("op-2", "t"),
            ),
        )
        bounded.at(cart, 4)!!.state["items"].asInt().assert().isEqualTo(10)
        runCatching { KernelStateReads(registry, emptyMap(), maxReplay = 0) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
        KernelStateReads.DEFAULT_MAX_REPLAY.assert().isEqualTo(10_000)
    }

    @Test
    fun `waiting for a minimum version fails when the log goes on past a lost version`(): Unit = runBlocking {
        addItems(3)
        val v1 = log.read(cart, 1, 1).toList().single()
        val v3 = log.read(cart, 3, 3).toList().single()
        for (minVersion in listOf(3, 2)) {
            var polls = 0
            val gapped = object : EventLog by log {
                override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
                    if (ref != cart) return log.read(ref, fromVersion, toVersion)
                    val visible = if (polls++ == 0) listOf(v1) else listOf(v1, v3)
                    return visible.filter { it.version in fromVersion..toVersion }.asFlow()
                }
            }
            val reads = KernelStateReads(
                registry,
                mapOf(CONTEXT to KernelStateReads.ContextReads(Kernel(gapped), snapshots)),
                minVersionWait = 500.milliseconds,
            )
            val failure = assertThrows<StateHistoryIncompleteException> {
                reads.latest(cart, minVersion)
            }
            failure.message.assert().describedAs("minVersion=$minVersion").contains("version 2 is missing")
            failure.cause.assert().describedAs("minVersion=$minVersion")
                .isInstanceOf(NonContiguousHistoryException::class.java)
        }
    }

    /**
     * The version a read that asks for version 2 answers, of a log that holds [first] at the first poll and [later]
     * from then on, and how often each poll read the log.
     */
    private suspend fun polled(
        first: List<EventStreamRecord>,
        later: List<EventStreamRecord>,
        timeSource: TimeSource,
    ): Pair<Int, List<Int>> {
        val asked = AtomicInteger()
        val perPoll = mutableListOf<Int>()
        val growing = object : EventLog by log {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
                asked.incrementAndGet()
                val held = if (perPoll.isEmpty()) first else later
                return held.filter { it.version in fromVersion..toVersion }.asFlow()
            }
        }
        val counting = object : ReplayGate {
            override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T {
                val before = asked.get()
                return read().also { perPoll += asked.get() - before }
            }
        }
        val reads = KernelStateReads(
            registry,
            mapOf(CONTEXT to KernelStateReads.ContextReads(Kernel(growing), snapshots)),
            counting,
            minVersionWait = 180.milliseconds,
            timeSource = timeSource,
        )
        return reads.latest(cart, 2)!!.version to perPoll
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `waiting for a minimum version answers it once it comes, with one read of the log`(): Unit = runTest {
        addItems(2)
        val (v1, v2) = log.read(cart).toList()
        val (version, perPoll) = polled(listOf(v1), listOf(v1, v2), testTimeSource)
        version.assert().isEqualTo(2)
        perPoll.drop(1).assert().containsExactly(1)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `waiting for a minimum version that never comes answers the last state, with one read of the log a poll`():
        Unit = runTest {
        addItems(1)
        val held = log.read(cart).toList()
        val (version, perPoll) = polled(held, held, testTimeSource)
        version.assert().isEqualTo(1)
        // Polled after 50, 100 and 150 ms, and at the end of the wait.
        perPoll.drop(1).assert().containsExactly(1, 1, 1, 1)
    }

    private suspend fun addItems(count: Int, from: Int = 1) {
        (from..count).forEach { version ->
            log.append(
                EventStreamRecord(
                    ref = cart,
                    version = version,
                    commandId = "cmd-$version",
                    requestId = "req-$version",
                    commandType = "shop.cart.AddItem",
                    commitTime = 1000L * version,
                    events = listOf(EventCodec().encode(cartModel, ItemAdded(version))),
                    scope = Scope("alice", null),
                    operator = Operator.of("op-$version", "t"),
                    appendId = "append-$version",
                ),
            )
        }
    }

    private companion object {
        const val CONTEXT = "shop"
    }
}
