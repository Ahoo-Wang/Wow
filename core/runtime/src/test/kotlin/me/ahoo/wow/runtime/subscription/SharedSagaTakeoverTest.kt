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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Checkpoint and parked-aggregate takeover tests for shared ordered saga subscriptions (#7453). */
class SharedSagaTakeoverTest {
    private val sales = "sales"
    private val orderType = AggregateType(sales, "order")
    private val runtimes = ArrayList<SubscriptionRuntime>()

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        runtimes.forEach { it.stop() }
        runtimes.clear()
    }

    private fun testOptions() = SubscriptionOptions(checkpointInterval = 20.milliseconds)

    private fun testGroup(name: String) = CheckpointGroup(LeaseGroup(sales, name))

    private suspend fun appendOrderStreams(log: InMemoryEventLog, count: Int): List<AggregateRef> =
        (1..count).map { idx ->
            val ref = orderType.ref("t-1", "o-$idx")
            log.append(
                EventStreamRecord(
                    ref = ref,
                    version = 1,
                    commandId = "c-$idx",
                    requestId = "r-$idx",
                    commandType = "sales.order.PlaceOrder",
                    commitTime = 1_000L + idx,
                    events = listOf(EventRecord("sales.order.OrderPlaced", 1, "{}")),
                    scope = Scope.NONE,
                    appendId = "append-$idx",
                ),
            )
            ref
        }

    @Test
    fun `shared subscription should take over lowest former member checkpoint and adopt parked entries`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val checkpoints = InMemoryCheckpointStore()
            val ledger = InMemoryFailureLedger()
            val group = testGroup("takeover")
            val refs = appendOrderStreams(log, 5)

            checkpoints.saveAll(
                group,
                listOf(Checkpoint.of("OrderSaga.onA", 0, 2L), Checkpoint.of("OrderSaga.onB", 0, 4L)),
            )
            val memberAId = SubscriptionId(sales, "OrderSaga.onA")
            val memberBId = SubscriptionId(sales, "OrderSaga.onB")
            val sharedId = SubscriptionId(sales, "OrderSaga.stock")
            ParkedAggregates(
                ledger
            ).park(ParkedAggregate.of(memberAId, refs[0], 0, fromVersion = 1, reason = "A fail", failedAt = 100L))
            ParkedAggregates(
                ledger
            ).park(ParkedAggregate.of(memberBId, refs[0], 0, fromVersion = 2, reason = "B fail", failedAt = 200L))
            ParkedAggregates(
                ledger
            ).park(ParkedAggregate.of(memberBId, refs[1], 0, fromVersion = 1, reason = "B fail 2", failedAt = 300L))

            val handled = CopyOnWriteArrayList<Long>()
            val shared = Subscription.saga(
                name = "OrderSaga.stock",
                filter = SubscriptionFilter(sales, setOf("order")),
                startFrom = StartFrom.END,
                memberNames = listOf("OrderSaga.onA", "OrderSaga.onB"),
            ) { entry ->
                handled += entry.position!!.sequence
                HandledEntry.NOTHING
            }

            val runtime = SubscriptionRuntime(group, log, checkpoints, ledger, listOf(shared), testOptions())
                .also { runtimes += it }
            runtime.start(setOf(0))

            eventually(3.seconds) { handled.size == 3 }
            handled.sorted().assert().containsExactly(3L, 4L, 5L)

            val adopted1 = ledger.parked(sharedId, refs[0])
            adopted1.assert().isNotNull()
            adopted1!!.fromVersion.assert().isEqualTo(1)
            ledger.parked(sharedId, refs[1]).assert().isNotNull()
            ledger.parked(memberAId, refs[0]).assert().isNull()
            ledger.parked(memberBId, refs[0]).assert().isNull()
            ledger.parked(memberBId, refs[1]).assert().isNull()
            runtime.orphans(runtime.saved(), 100).assert().isEmpty()
            runtime.stop()
        }

    @Test
    fun `operator start override should take precedence over takeover`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val checkpoints = InMemoryCheckpointStore()
        val ledger = InMemoryFailureLedger()
        val group = testGroup("override")
        appendOrderStreams(log, 3)
        checkpoints.saveAll(group, listOf(Checkpoint.of("OrderSaga.onA", 0, 1L), Checkpoint.of("OrderSaga.onB", 0, 2L)))

        val handledOverride = CopyOnWriteArrayList<Long>()
        val sharedId = SubscriptionId(sales, "OrderSaga.stock")
        val shared = Subscription.saga(
            name = "OrderSaga.stock",
            filter = SubscriptionFilter(sales, setOf("order")),
            startFrom = StartFrom.BEGINNING,
            memberNames = listOf("OrderSaga.onA", "OrderSaga.onB"),
        ) { entry ->
            handledOverride += entry.position!!.sequence
            HandledEntry.NOTHING
        }
        val runtime = SubscriptionRuntime(
            group = group,
            log = log,
            checkpoints = checkpoints,
            ledger = ledger,
            subscriptions = listOf(shared),
            options = SubscriptionOptions(
                checkpointInterval = 20.milliseconds,
                starts = mapOf(sharedId to SubscriptionStart.End),
            ),
        ).also { runtimes += it }
        runtime.start(setOf(0))
        checkpoints.loadCheckpoint(group, "OrderSaga.stock", 0)?.position.assert().isEqualTo(3L)
        handledOverride.assert().isEmpty()
        runtime.stop()
    }

    @Test
    fun `an added shared saga should take former member checkpoints over unless past the head`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val checkpoints = InMemoryCheckpointStore()
        val ledger = InMemoryFailureLedger()
        val group = testGroup("dynamic")
        appendOrderStreams(log, 3)
        checkpoints.saveAll(group, listOf(Checkpoint.of("OrderSaga.onA", 0, 1L), Checkpoint.of("OrderSaga.onB", 0, 2L)))

        val runtime = SubscriptionRuntime(group, log, checkpoints, ledger, emptyList(), testOptions())
            .also { runtimes += it }
        runtime.start(setOf(0))
        runtime.stop()

        val handledDynamic = CopyOnWriteArrayList<Long>()
        val dynamicShared = Subscription.saga(
            name = "OrderSaga.dynamic",
            filter = SubscriptionFilter(sales, setOf("order")),
            startFrom = StartFrom.END,
            memberNames = listOf("OrderSaga.onA", "OrderSaga.onB"),
        ) { entry ->
            handledDynamic += entry.position!!.sequence
            HandledEntry.NOTHING
        }
        runtime.add(dynamicShared)
        runtime.start(setOf(0))
        eventually(3.seconds) { handledDynamic.size == 2 }
        handledDynamic.sorted().assert().containsExactly(2L, 3L)
        runtime.stop()

        checkpoints.saveAll(group, listOf(Checkpoint.of("OrderSaga.futureA", 0, 99L)))
        val pastHeadShared = Subscription.saga(
            name = "OrderSaga.pastHead",
            filter = SubscriptionFilter(sales, setOf("order")),
            startFrom = StartFrom.END,
            memberNames = listOf("OrderSaga.futureA", "OrderSaga.futureB"),
        ) { HandledEntry.NOTHING }
        runtime.add(pastHeadShared)
        assertThrownBy<CheckpointPastHeadException> { runBlocking { runtime.start(setOf(0)) } }
        runtime.isRunning.assert().isFalse()
    }
}
