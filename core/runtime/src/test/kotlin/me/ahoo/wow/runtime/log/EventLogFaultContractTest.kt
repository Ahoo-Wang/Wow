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

package me.ahoo.wow.runtime.log

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.NonContiguousHistoryException
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.timer.CancelOrder
import me.ahoo.wow.runtime.timer.OrderCancelled
import me.ahoo.wow.runtime.timer.OrderPaid
import me.ahoo.wow.runtime.timer.OrderPlaced
import me.ahoo.wow.runtime.timer.OrderState
import me.ahoo.wow.runtime.timer.PAY_TIMEOUT
import me.ahoo.wow.runtime.timer.PayOrder
import me.ahoo.wow.runtime.timer.PlaceOrder
import me.ahoo.wow.runtime.timer.SHOP
import me.ahoo.wow.runtime.timer.TimersSubscription
import me.ahoo.wow.runtime.timer.order
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CommittedRequest
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.VersionPages
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.tck.log.EventLogSpec
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Exercises the `EventLogSpec` mid-write disconnect (all-or-none events + schedules) and removed-entry (tail stalls at
 * hole, reads expose version gap) contracts against an in-memory log, and verifies their end-to-end effect with
 * [Kernel] and [TimersSubscription].
 */
class EventLogFaultContractTest {
    private val codec = EventCodec()
    private val owner = Scope("alice", "space-a")
    private val alice = Operator.of("alice", "t")

    private val multiEventModel = aggregate<OrderState>(SHOP, "order") {
        initial { OrderState() }
        decide<PlaceOrder>(Creation.REQUIRED) { _, body ->
            schedule(PAY_TIMEOUT, ScheduleRule.after(body.payWithinMillis.milliseconds), CancelOrder("unpaid"))
            Decision.events(OrderPlaced(body.payWithinMillis), OrderPaid(paid = false))
        }
        decide<PayOrder> { _, _ ->
            cancelSchedule(PAY_TIMEOUT)
            Decision.events(OrderPaid(paid = true))
        }
        decide<CancelOrder> { _, body ->
            Decision.events(OrderCancelled(body.reason))
        }
        evolve<OrderPlaced> { status = "PLACED" }
        evolve<OrderPaid> { if (it.paid) status = "PAID" }
        evolve<OrderCancelled> { status = "CANCELLED" }
    }

    @Nested
    inner class InMemoryContract : EventLogSpec() {
        private val stores = ConcurrentHashMap<String, InMemoryEventLog>()
        private val removedPositions = ConcurrentHashMap<String, MutableSet<LogPosition>>()

        private fun baseOf(context: String, partitions: Int): InMemoryEventLog =
            stores.computeIfAbsent(context) { InMemoryEventLog(partitions, context) }

        private fun removedOf(context: String): MutableSet<LogPosition> =
            removedPositions.computeIfAbsent(context) { ConcurrentHashMap.newKeySet() }

        override fun createLog(context: String, partitions: Int): EventLog =
            FaultableInMemoryLog(baseOf(context, partitions), removedOf(context))

        override fun createSnapshots(context: String): SnapshotStore = InMemorySnapshotStore()

        override val opensOneStorePerContext: Boolean = true

        override val requestKeySpansType: Boolean = true

        override fun holdingLog(context: String, partitions: Int, hold: () -> Unit): EventLog? = null

        override fun refused(stream: EventStreamRecord): EventStreamRecord? = null

        override fun unwritableType(context: String, partitions: Int, unwritable: AggregateType): EventLog? = null

        override fun failingReadAfterWrite(context: String, partitions: Int): EventLog? = null

        override fun losingAnswer(context: String, partitions: Int, lost: () -> Unit): EventLog =
            FaultableInMemoryLog(
                baseOf(context, partitions),
                removedOf(context),
                loseFirstAnswer = lost,
            )

        override fun disconnectingWrite(
            context: String,
            partitions: Int,
            disconnected: () -> Unit,
        ): EventLog = FaultableInMemoryLog(
            baseOf(context, partitions),
            removedOf(context),
            disconnectFirstWrite = disconnected,
        )

        override suspend fun removeEntry(log: EventLog, entry: LogEntry): Boolean =
            removedOf(entry.stream.ref.type.context).add(entry.position)
    }

    @Test
    fun `a command with multiple events and a schedule whose write disconnects leaves all events and timers or none`():
        Unit = runBlocking {
        // Path 1: disconnect before commit -> neither domain events nor schedule/timer exist.
        run {
            val base = InMemoryEventLog(1, SHOP)
            val disconnected = AtomicBoolean()
            val faulty = FaultableInMemoryLog(
                base,
                ConcurrentHashMap.newKeySet(),
                disconnectFirstWrite = { disconnected.set(true) },
            )
            val kernel = Kernel(faulty, codec)
            val ref = order("o-rolled-back")
            val outcome = kernel.execute(
                multiEventModel,
                Command("c-1", "r-1", ref, PlaceOrder(payWithinMillis = 5_000L), scope = owner, operator = alice),
            )
            disconnected.get().assert().isTrue()
            outcome.assert().isInstanceOf(CommandOutcome.Unknown::class.java)
            base.read(ref).toList().assert().isEmpty()
            val timerStore = InMemoryTimerStore()
            val timers = TimersSubscription(SHOP, timerStore, 1)
            base.read(ref).toList().forEach { stream ->
                if (timers.subscription.takes(stream)) {
                    timers.subscription.handle(SubscribedEntry(stream, null, stream.events))
                }
            }
            timerStore.due(setOf(0), Long.MAX_VALUE, perPartition = 10).assert().isEmpty()
        }

        // Path 2: disconnect after commit (reply lost) -> all domain events AND the scheduled timer materialize together.
        run {
            val base = InMemoryEventLog(1, SHOP)
            val lost = AtomicBoolean()
            val faulty = FaultableInMemoryLog(
                base,
                ConcurrentHashMap.newKeySet(),
                loseFirstAnswer = { lost.set(true) },
            )
            val kernel = Kernel(faulty, codec)
            val ref = order("o-committed")
            val outcome = kernel.execute(
                multiEventModel,
                Command("c-2", "r-2", ref, PlaceOrder(payWithinMillis = 5_000L), scope = owner, operator = alice),
            )
            lost.get().assert().isTrue()
            // Kernel resolves the lost answer by reading the committed version back.
            outcome.assert().isInstanceOf(CommandOutcome.Committed::class.java)
            val committed = base.read(ref).toList().single()
            committed.events.map { it.name }.assert().containsExactly(
                "shop.order.OrderPlaced",
                "shop.order.OrderPaid",
                "wow.schedule.ScheduleSet",
            )
            val timerStore = InMemoryTimerStore()
            val timers = TimersSubscription(SHOP, timerStore, 1)
            timers.subscription.handle(SubscribedEntry(committed, null, committed.events))
            timerStore.due(setOf(0), Long.MAX_VALUE, perPartition = 10).map { it.key }.assert()
                .containsExactly(PAY_TIMEOUT)
        }
    }

    @Test
    fun `removing a committed entry stalls tail and makes kernel commands and reads report incomplete history`(): Unit =
        runBlocking {
            val base = InMemoryEventLog(1, SHOP)
            val removed = ConcurrentHashMap.newKeySet<LogPosition>()
            val log = FaultableInMemoryLog(base, removed)
            val kernel = Kernel(log, codec)
            val ref = order("o-holed")

            kernel.execute(
                multiEventModel,
                Command("c-1", "r-1", ref, PlaceOrder(payWithinMillis = 5_000L), scope = owner, operator = alice),
            ).assert().isInstanceOf(CommandOutcome.Committed::class.java)
            kernel.execute(
                multiEventModel,
                Command("c-2", "r-2", ref, PayOrder(), scope = owner, operator = alice),
            ).assert().isInstanceOf(CommandOutcome.Committed::class.java)
            kernel.execute(
                multiEventModel,
                Command("c-3", "r-3", ref, CancelOrder("late"), scope = owner, operator = alice),
            ).assert().isInstanceOf(CommandOutcome.Committed::class.java)

            val pos1 = checkNotNull(log.positionOf(ref, 1))
            val pos2 = checkNotNull(log.positionOf(ref, 2))
            removed.add(pos2)

            // Tail stops at the missing sequence 2 rather than stepping over to sequence 3.
            withTimeout(5.seconds) { log.tail(0).first() }.position.assert().isEqualTo(pos1)
            withTimeoutOrNull(300.milliseconds) { log.tail(0, after = pos1.sequence).first() }.assert().isNull()

            // Kernel commands and state reads detect the hole and report incomplete history.
            assertThrows<NonContiguousHistoryException> {
                kernel.execute(
                    multiEventModel,
                    Command("c-4", "r-4", ref, CancelOrder("again"), scope = owner, operator = alice),
                )
            }.detail.assert().isEqualTo("The history of $ref is incomplete: version 2 is missing.")

            assertThrows<NonContiguousHistoryException> {
                kernel.stateAt(multiEventModel, ref, 3)
            }.detail.assert().isEqualTo("The history of $ref is incomplete: version 2 is missing.")
        }

    /**
     * Wraps [InMemoryEventLog] with one-shot mid-write disconnect / lost-answer injection and removed-entry filtering
     * so `tail` stops at removed sequences while aggregate reads expose the version gap.
     */
    private class FaultableInMemoryLog(
        private val delegate: InMemoryEventLog,
        private val removed: Set<LogPosition>,
        private val disconnectFirstWrite: (() -> Unit)? = null,
        private val loseFirstAnswer: (() -> Unit)? = null,
    ) : EventLog by delegate {
        private val faulted = AtomicBoolean(false)

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            if (disconnectFirstWrite != null && faulted.compareAndSet(false, true)) {
                disconnectFirstWrite.invoke()
                throw IOException("connection dropped mid-write")
            }
            val outcome = delegate.append(stream, transport)
            if (loseFirstAnswer != null && faulted.compareAndSet(false, true)) {
                loseFirstAnswer.invoke()
                throw IOException("reply lost after commit")
            }
            return outcome
        }

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
            if (disconnectFirstWrite != null && faulted.compareAndSet(false, true)) {
                disconnectFirstWrite.invoke()
                throw IOException("connection dropped mid-write")
            }
            val outcomes = delegate.appendAll(streams)
            if (loseFirstAnswer != null && faulted.compareAndSet(false, true)) {
                loseFirstAnswer.invoke()
                throw IOException("reply lost after commit")
            }
            return outcomes
        }

        override fun tail(partition: Int, after: Long?): Flow<LogEntry> = flow {
            delegate.tail(partition, after).collect { entry ->
                if (entry.position in removed) {
                    awaitCancellation()
                }
                emit(entry)
            }
        }

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
            delegate.readEntries(ref, fromVersion, toVersion).collect { entry ->
                if (entry.position !in removed) emit(entry.stream)
            }
        }

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> = flow {
            delegate.readEntries(ref, fromVersion, toVersion).collect { entry ->
                if (entry.position !in removed) emit(entry)
            }
        }

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail {
            require(fromVersion >= 1) { "A stream has a version from 1." }
            require(earlier >= 0) { "At most a non-negative number of earlier requests." }
            val all = delegate.readEntries(ref).toList().filter { it.position !in removed }.map { it.stream }
            val tail = all.filter { it.version >= fromVersion }.take(VersionPages.SIZE)
            val prior = all.filter { it.version < fromVersion }.takeLast(earlier).asReversed()
                .map(CommittedRequest::of)
            return AggregateTail(tail, prior)
        }

        override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
            delegate.positionOf(ref, version)?.takeUnless { it in removed }

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
            findByRequestId(ref.type, ref.tenantId, requestId)

        override suspend fun findByRequestId(
            type: AggregateType,
            tenantId: String,
            requestId: String,
        ): RequestLookup? {
            val found = delegate.findByRequestId(type, tenantId, requestId)
            if (found is EventStreamRecord) {
                val pos = delegate.positionOf(found.ref, found.version)
                if (pos != null && pos in removed) return null
            }
            return found
        }
    }
}
