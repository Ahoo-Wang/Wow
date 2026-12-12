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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * What a member of a shared ordered saga subscription leaves parked under its former name is the shared
 * subscription's wherever it starts and whenever it is parked (#7453, #8835, #8841): a member that moves in after the
 * shared subscription saved a checkpoint, an operator's `start` override, a node of the release before that parks
 * under the member's name in a rolling upgrade, at a start or while the partition runs. The adopted entry holds the
 * aggregate's later commits and is retried under the shared name; an adoption run twice converges on one entry.
 *
 * Retries are due an hour after a failure on a clock that stands still, so none runs unless a row moves the clock.
 */
class LateSharedMemberTakeoverTest {
    private val sales = "sales"
    private val orderType = AggregateType(sales, "order")
    private val sharedId = SubscriptionId(sales, SHARED)
    private val onAId = SubscriptionId(sales, ON_A)
    private val onCId = SubscriptionId(sales, ON_C)
    private val clock = TestClock()
    private val log = InMemoryEventLog(partitions = 1)
    private val checkpoints = InMemoryCheckpointStore()
    private val ledger = InMemoryFailureLedger()
    private val group = CheckpointGroup(LeaseGroup(sales, "late-member"))
    private val handled = CopyOnWriteArrayList<Long>()
    private val runtimes = ArrayList<SubscriptionRuntime>()

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        runtimes.forEach { it.stop() }
        runtimes.clear()
    }

    private fun orderStream(ref: AggregateRef, version: Int) = EventStreamRecord(
        ref = ref,
        version = version,
        commandId = "c-${ref.id}-$version",
        requestId = "r-${ref.id}-$version",
        commandType = "sales.order.PlaceOrder",
        commitTime = 1_000L + version,
        events = listOf(EventRecord("sales.order.OrderPlaced", version, "{}")),
        scope = Scope.NONE,
    )

    /** o-1 to o-5 at their first versions: positions 1 to 5. */
    private suspend fun appendOrders(): List<AggregateRef> = (1..5).map { idx ->
        orderType.ref("t-1", "o-$idx").also { log.append(orderStream(it, 1)) }
    }

    private fun parking(subscription: SubscriptionId, ref: AggregateRef, fromVersion: Int = 1) =
        ParkedAggregate(subscription, ref, 0, fromVersion = fromVersion, reason = "fail", failedAt = clock.millis())

    private fun runtime(
        members: List<String> = listOf(ON_A, ON_B, ON_C),
        starts: Map<SubscriptionId, SubscriptionStart> = emptyMap(),
    ) = SubscriptionRuntime(
        group,
        log,
        checkpoints,
        ledger,
        listOf(
            Subscription.saga(
                name = SHARED,
                filter = SubscriptionFilter(sales, setOf("order")),
                startFrom = StartFrom.END,
                memberNames = members,
            ) { entry ->
                handled += entry.position!!.sequence
                HandledEntry.NOTHING
            },
        ),
        SubscriptionOptions(
            checkpointInterval = 20.milliseconds,
            parked = ParkedRetryOptions(ParkedRetrySpec(initialBackoff = 1.hours), scanInterval = 5.milliseconds),
            starts = starts,
        ),
        clock,
    ).also { runtimes += it }

    /** Waits until [runtime]'s shared subscription has come past [position]: what it passed and did not handle is held. */
    private suspend fun passed(runtime: SubscriptionRuntime, position: Long) =
        eventually { (runtime.progress(SHARED, 1) ?: 0L) >= position }

    @Test
    fun `a handler moved into a shared subscription with a checkpoint leaves it its parked aggregate (#8841)`(): Unit =
        runBlocking {
            val refs = appendOrders()
            // onA and onB already share the subscription, which read the partition to its end; onC stood alone at 2.
            checkpoints.save(group, SHARED, 0, 5L)
            checkpoints.save(group, ON_C, 0, 2L)
            ledger.park(parking(onCId, refs[1]))
            log.append(orderStream(refs[1], 2))

            val runtime = runtime()
            runtime.start(setOf(0))
            passed(runtime, 6L)

            // o-2's second commit waits for the retry of its first.
            handled.assert().doesNotContain(6L)
            ledger.parked(sharedId, refs[1])?.fromVersion.assert().isEqualTo(1)
            ledger.parked(onCId, refs[1]).assert().isNull()
        }

    @Test
    fun `an operator start override says where the subscription reads from, not what is parked (#8841)`(): Unit =
        runBlocking {
            val refs = appendOrders()
            // onA and onB stand alone at 1 and at 3, and onA holds o-1; both move into a new shared subscription.
            checkpoints.save(group, ON_A, 0, 1L)
            checkpoints.save(group, ON_B, 0, 3L)
            ledger.park(parking(onAId, refs[0]))

            val runtime = runtime(listOf(ON_A, ON_B), mapOf(sharedId to SubscriptionStart.End))
            runtime.start(setOf(0))

            ledger.parked(sharedId, refs[0])?.fromVersion.assert().isEqualTo(1)
            ledger.parked(onAId, refs[0]).assert().isNull()
            checkpoints.load(group, SHARED, 0).assert().isEqualTo(5L)
        }

    @Test
    fun `an entry a node of the release before parks under the member name is taken at the next start`(): Unit =
        runBlocking {
            val refs = appendOrders()
            // onC stands alone at 5 and moves in: the shared subscription's first start takes it over there.
            checkpoints.save(group, ON_C, 0, 5L)
            runtime().apply { start(setOf(0)) }.stop()
            checkpoints.load(group, SHARED, 0).assert().isEqualTo(5L)

            // Meanwhile a node of the release before, which still runs onC alone, parks o-2 under onC's name.
            ledger.park(parking(onCId, refs[1]))
            log.append(orderStream(refs[1], 2))
            val runtime = runtime()
            runtime.start(setOf(0))
            passed(runtime, 6L)

            handled.assert().doesNotContain(6L)
            ledger.parked(sharedId, refs[1]).assert().isNotNull()
            ledger.parked(onCId, refs[1]).assert().isNull()
        }

    @Test
    fun `an entry parked under the member name while the partition runs is taken by a scan`(): Unit = runBlocking {
        val refs = appendOrders()
        checkpoints.save(group, SHARED, 0, 5L)
        val runtime = runtime()
        runtime.start(setOf(0))

        // A node of the release before takes a rejection receipt of onC's command and parks o-2 under onC's name.
        ledger.park(parking(onCId, refs[1]))
        // A scan took it over, then told the worker and scheduled its retry.
        eventually { ledger.parked(sharedId, refs[1])?.nextAttemptAt != null }
        ledger.parked(onCId, refs[1]).assert().isNull()
        log.append(orderStream(refs[1], 2))
        passed(runtime, 6L)

        handled.assert().doesNotContain(6L)
    }

    @Test
    fun `an adopted entry is retried under the shared name, its later commit after it`(): Unit = runBlocking {
        val refs = appendOrders()
        checkpoints.save(group, SHARED, 0, 5L)
        checkpoints.save(group, ON_C, 0, 2L)
        ledger.park(parking(onCId, refs[1]))
        log.append(orderStream(refs[1], 2))
        val runtime = runtime()
        runtime.start(setOf(0))
        passed(runtime, 6L)

        clock.advance(1.hours)
        eventually { ledger.parked(sharedId, refs[1]) == null }

        handled.assert().containsExactly(2L, 6L)
        ledger.parked(onCId, refs[1]).assert().isNull()
    }

    @Test
    fun `an adopted entry earlier than the shared subscription's own parks the aggregate from the earlier version`(): Unit =
        runBlocking {
            val refs = appendOrders()
            log.append(orderStream(refs[1], 2))
            checkpoints.save(group, SHARED, 0, 6L)
            ledger.park(parking(sharedId, refs[1], fromVersion = 2))
            ledger.park(parking(onCId, refs[1], fromVersion = 1))

            runtime().start(setOf(0))

            ledger.parked(sharedId, refs[1])?.fromVersion.assert().isEqualTo(1)
            ledger.parked(onCId, refs[1]).assert().isNull()
        }

    @Test
    fun `an adoption a crash cut between its park and its resolve converges on one entry at the next start`(): Unit =
        runBlocking {
            val refs = appendOrders()
            checkpoints.save(group, SHARED, 0, 5L)
            // The park under the shared name was written; the resolve under onC's was not.
            ledger.park(parking(sharedId, refs[1]))
            ledger.park(parking(onCId, refs[1]))

            runtime().start(setOf(0))

            ledger.list(sharedId).map { it.ref to it.fromVersion }.assert().containsExactly(refs[1] to 1)
            ledger.list(onCId).assert().isEmpty()
        }

    private companion object {
        const val SHARED = "OrderSaga.stock"
        const val ON_A = "OrderSaga.onA"
        const val ON_B = "OrderSaga.onB"
        const val ON_C = "OrderSaga.onC"
    }
}
