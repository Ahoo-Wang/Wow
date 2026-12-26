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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How many parked entries a worker runs at once: at most its in-flight bound, each holding a retry permit of its own
 * from before it is claimed, apart from the permits its live entries hold, so neither keeps the other waiting.
 */
class ParkedRetriesBoundTest {
    /** One partition, so one worker holds every entry. */
    private val inner = InMemoryEventLog(partitions = 1)
    private val ledger = InMemoryFailureLedger()
    private val clock = TestClock()
    private val id = SubscriptionId("shop", NAME)

    /** While a retry is wanted, the handler fails no more: a first attempt of each aggregate parks it. */
    private val retrying = AtomicReference(false)

    /** While set, a handled entry of an aggregate it names waits for it. */
    private val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val handled = ConcurrentHashMap.newKeySet<String>()
    private val entered = ConcurrentHashMap.newKeySet<String>()

    /** While set, a retry's read of the aggregate it names waits for it. */
    private val reads = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val openedReads = ConcurrentHashMap.newKeySet<String>()
    private val activeReads = AtomicInteger()
    private val maxConcurrentReads = AtomicInteger()

    /** A retry reads its aggregate's entries with [EventLog.readEntries]: that read is the one held. */
    private val log = object : EventLog by inner {
        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
            inner.readEntries(ref, fromVersion, toVersion).onStart {
                openedReads += ref.id
                val current = activeReads.incrementAndGet()
                maxConcurrentReads.accumulateAndGet(current, ::maxOf)
                reads[ref.id]?.await()
            }.onCompletion {
                activeReads.decrementAndGet()
            }
    }
    private val appender = Appender(log)

    private val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
        if (!retrying.get()) error("${entry.ref.id} fails")
        entered += entry.ref.id
        gates[entry.ref.id]?.await()
        handled += entry.ref.id
    }

    private val runtime = runtime(subscription, IN_FLIGHT)

    /** The runtime of [subscription], started on the one partition by [parked]. */
    private fun runtime(subscription: Subscription, maxInFlight: Int) = SubscriptionRuntime(
        testGroup("group"),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(subscription),
        // Several aggregates failing at once is no outage here: the partition is not paused for it.
        testOptions(maxInFlight = maxInFlight, maxAttempts = 1).copyWith(
            parked = ParkedRetryOptions(SPEC, scanInterval = 5.milliseconds),
            systemic = SystemicFailureOptions(failingAggregates = Int.MAX_VALUE),
        ),
        clock,
    )

    private var started: SubscriptionRuntime? = null

    @AfterEach
    fun stop(): Unit = runBlocking { started?.stop() }

    /**
     * Parks [ids] in [runtime], each on its first attempt and one after another, as an outage parks them over time,
     * then makes their retries due unless [due] is false.
     */
    private suspend fun parked(vararg ids: String, due: Boolean = true, runtime: SubscriptionRuntime = this.runtime) {
        started = runtime
        runtime.start(setOf(0))
        ids.forEachIndexed { index, ref ->
            appender.append(ref)
            eventually { ledger.list(id).size == index + 1 }
        }
        retrying.set(true)
        if (due) {
            clock.advance(SPEC.initialBackoff)
        }
    }

    private suspend fun retries(ref: String): Int = ledger.parked(id, cart(ref))?.retries ?: -1

    @Test
    fun `a scan should start no more parked entries than the in-flight bound, leaving the others unclaimed`(): Unit =
        runBlocking {
            val ids = listOf("a", "b", "c", "d", "e")
            ids.forEach { gates[it] = CompletableDeferred() }
            parked(*ids.toTypedArray())

            eventually { ids.count { retries(it) == 1 } == IN_FLIGHT }
            // Several scans later still: the others wait as read, no retry spent and no claim running.
            repeat(SCANS) { delay(5) }
            ids.count { retries(it) == 1 }.assert().isEqualTo(IN_FLIGHT)
            ids.count { retries(it) == 0 }.assert().isEqualTo(ids.size - IN_FLIGHT)

            ids.forEach { gates.getValue(it).complete(Unit) }
            eventually { ledger.list(id).isEmpty() }
            handled.assert().containsAll(ids)
        }

    /**
     * What an outage parked comes due together (#10807): each retry is leased, those whose records the sink's budget
     * has no room for wait before their attempt without burning a retry count (#10767), holding no records.
     */
    @Test
    fun `a sink's retries due together should hold no more records than its budget has room for`(): Unit = runBlocking {
        val budget = RecordBudget(slots = ROOM) { ROOM * RECORD }
        val gate = CompletableDeferred<Unit>()
        val held = AtomicInteger()
        val mostHeld = AtomicInteger()
        val sink = Subscription.sink(
            NAME,
            SubscriptionFilter("shop"),
            StartFrom.BEGINNING,
            EntryDecoder.RECORDS,
            takesEventless = false,
            externalSink = ExternalSink(records = budget),
        ) { entry ->
            if (!retrying.get()) error("${entry.ref.id} fails")
            checkNotNull(currentCoroutineContext()[RecordBudget.Grant]).built(RECORD)
            mostHeld.accumulateAndGet(held.incrementAndGet(), ::maxOf)
            gate.await()
            held.decrementAndGet()
            handled += entry.ref.id
        }
        val ids = List(OUTAGE) { "o-$it" }
        parked(*ids.toTypedArray(), runtime = runtime(sink, maxInFlight = OUTAGE))

        eventually { held.get() == ROOM && budget.waiters == OUTAGE - ROOM }
        ids.count { retries(it) == 1 }.assert().isEqualTo(ROOM)
        ids.count { retries(it) == 0 }.assert().isEqualTo(OUTAGE - ROOM)
        budget.heldBytes.assert().isEqualTo(ROOM * RECORD)

        gate.complete(Unit)
        eventually { ledger.list(id).isEmpty() && budget.heldBytes == 0L }
        handled.assert().containsExactlyInAnyOrderElementsOf(ids)
        mostHeld.get().assert().isEqualTo(ROOM)
        budget.waiters.assert().isEqualTo(0)
    }

    @Test
    fun `live entries holding every live permit should not keep a due retry from starting`(): Unit = runBlocking {
        parked("p", due = false)
        // Live entries of other aggregates, held in their handler: every live permit is taken.
        listOf("q", "r").forEach { gates[it] = CompletableDeferred() }
        appender.append("q")
        appender.append("r")
        eventually { entered.containsAll(listOf("q", "r")) }

        // Only now due: the retry is leased and reads its entries, its handling waiting behind the live ones under the
        // throttle, where it is not counted yet (#10767).
        clock.advance(SPEC.initialBackoff)
        eventually { "p" in openedReads }
        retries("p").assert().isEqualTo(0)

        listOf("q", "r").forEach { gates.getValue(it).complete(Unit) }
        eventually { ledger.list(id).isEmpty() && handled.containsAll(listOf("p", "q", "r")) }
    }

    @Test
    fun `retries holding every retry permit should not delay a live entry's admission`(): Unit = runBlocking {
        reads["a"] = CompletableDeferred()
        reads["b"] = CompletableDeferred()
        parked("a", "b")
        eventually { openedReads.containsAll(listOf("a", "b")) }

        // Both retries are in hand, held in their reads; a live entry is admitted and handled all the same.
        appender.append("live")
        eventually { "live" in handled }

        reads.values.forEach { it.complete(Unit) }
        eventually { ledger.list(id).isEmpty() }
    }

    @Test
    fun `replays of parkings resolved elsewhere should be bounded by retryPermits`(): Unit = runBlocking {
        val ids = listOf("a", "b", "c", "d", "e")
        ids.forEach { reads[it] = CompletableDeferred() }
        parked(*ids.toTypedArray(), due = false)
        // Resolve every entry behind the worker, then hold back a second entry for each so all 5 are due for replay.
        ids.forEach { ParkedAggregates(ledger).resolve(checkNotNull(ledger.parked(id, cart(it))).token) }
        ids.forEach { appender.append(it) }

        eventually { openedReads.size == IN_FLIGHT }
        // Multiple scans later, excess due aggregates wait for permits rather than fanning out all 5 reads at once.
        repeat(SCANS) { delay(5) }
        openedReads.size.assert().isEqualTo(IN_FLIGHT)
        maxConcurrentReads.get().assert().isEqualTo(IN_FLIGHT)

        // Release the first wave: the next wave takes up to IN_FLIGHT permits, still bounded.
        openedReads.toList().forEach { reads.getValue(it).complete(Unit) }
        eventually { openedReads.size == IN_FLIGHT * 2 }
        repeat(SCANS) { delay(5) }
        openedReads.size.assert().isEqualTo(IN_FLIGHT * 2)
        maxConcurrentReads.get().assert().isLessThanOrEqualTo(IN_FLIGHT)

        // Release everything: all 5 complete.
        reads.values.forEach { it.complete(Unit) }
        eventually { handled.containsAll(ids) }
        maxConcurrentReads.get().assert().isLessThanOrEqualTo(IN_FLIGHT)
    }

    @Test
    fun `a resolved-elsewhere replay should wait while scheduled retries hold all permits then run on the next scan`():
        Unit = runBlocking {
        reads["a"] = CompletableDeferred()
        reads["b"] = CompletableDeferred()
        parked("a", "b", "c", due = false)
        // Resolve c behind the worker and hold back a second entry for c, while a and b hold all retry permits.
        ParkedAggregates(ledger).resolve(checkNotNull(ledger.parked(id, cart("c"))).token)
        clock.advance(SPEC.initialBackoff)
        eventually { openedReads.containsAll(listOf("a", "b")) }
        appender.append("c")

        repeat(SCANS) { delay(5) }
        ("c" in openedReads).assert().isFalse()

        // Once a permit frees, c is replayed promptly (dueAgain kept it due for the next scan).
        reads.getValue("a").complete(Unit)
        reads.getValue("b").complete(Unit)
        eventually { "c" in handled && ledger.list(id).isEmpty() }
    }

    @Test
    fun `an entry whose parking is gone should wait for no permit, nor for the replay that does (#10760)`(): Unit =
        runBlocking {
            reads["a"] = CompletableDeferred()
            reads["b"] = CompletableDeferred()
            parked("a", "b", "c", due = false)
            listOf("a", "b").forEach {
                ParkedAggregates(ledger).request(
                    checkNotNull(ledger.parked(id, cart(it))).token,
                    LedgerRequest.RETRY,
                )
            }
            eventually { openedReads.size == IN_FLIGHT }
            ParkedAggregates(ledger).resolve(checkNotNull(ledger.parked(id, cart("c"))).token)
                .removedOrNull.assert().isNotNull()

            // The checkpoint passes it, parked again: the retries that hold the permits may wait for that (#8967).
            val held = appender.append("c")
            eventually { runtime.positions().single().watermark >= held }
            ledger.parked(id, cart("c"))!!.fromVersion.assert().isEqualTo(1)
            repeat(SCANS) { delay(5) }
            ("c" in openedReads).assert().isFalse()

            reads.values.forEach { it.complete(Unit) }
            eventually { "c" in handled && ledger.list(id).isEmpty() }
        }

    private companion object {
        const val NAME = "bounded"
        const val IN_FLIGHT = 2
        const val SCANS = 10

        /** The entries an outage parked, how many of their records there is room for, and what each weighs. */
        const val OUTAGE = 20
        const val ROOM = 4
        const val RECORD = 100L
        val SPEC = ParkedRetrySpec(maxRetries = 3, initialBackoff = 1.seconds, claimTtl = 10.seconds)
    }
}
