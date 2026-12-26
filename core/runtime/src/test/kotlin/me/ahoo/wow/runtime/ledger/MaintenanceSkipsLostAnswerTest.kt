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

package me.ahoo.wow.runtime.ledger

import ch.qos.logback.classic.Level
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies that [MaintenanceSkips] tells of a skipped aggregate (both warning log and [ObservedEvent.MaintenanceSkipped])
 * once even when its ledger write applies and loses its answer, across single lost answers, ledger outages, concurrent
 * resolutions, cancellations/errors, and concurrent parts (#10959).
 */
class MaintenanceSkipsLostAnswerTest {
    private val type = AggregateType("office", "document")
    private val parked = SubscriptionId("office", MaintenanceSkips.ACCESS_WALK)
    private val fixedClock = Clock.fixed(Instant.ofEpochMilli(1_000_000L), ZoneOffset.UTC)

    private sealed interface InsertFate {
        data class Lost(val thrown: Throwable) : InsertFate
        data class Refused(val thrown: Throwable) : InsertFate
        data class Gated(val applied: CompletableDeferred<Unit>, val release: CompletableDeferred<Unit>) : InsertFate
    }

    private class UnansweringLedger(val inner: InMemoryFailureLedger = InMemoryFailureLedger()) : FailureLedger by inner {
        val inserts = AtomicInteger()
        private val insertFates = ArrayDeque<InsertFate>()
        private val readFailures = ArrayDeque<Throwable>()

        fun onInsert(vararg fates: InsertFate) = synchronized(insertFates) { insertFates.addAll(fates) }

        fun onRead(vararg failures: Throwable) = synchronized(readFailures) { readFailures.addAll(failures) }

        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
            row(subscription, ref)?.takeIf { it.parked }

        override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            synchronized(readFailures) { readFailures.removeFirstOrNull() }?.let { throw it }
            return inner.row(subscription, ref)
        }

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
            if (before == null && after != null) {
                inserts.incrementAndGet()
                val fate = synchronized(insertFates) { insertFates.removeFirstOrNull() }
                return when (fate) {
                    null -> inner.replace(null, after)
                    is InsertFate.Refused -> throw fate.thrown
                    is InsertFate.Lost -> {
                        inner.replace(null, after)
                        throw fate.thrown
                    }
                    is InsertFate.Gated -> {
                        val applied = inner.replace(null, after)
                        fate.applied.complete(Unit)
                        fate.release.await()
                        applied
                    }
                }
            }
            return inner.replace(before, after)
        }
    }

    private class Fixture(val clock: Clock) {
        val ledger = UnansweringLedger()
        val observed = CopyOnWriteArrayList<ObservedEvent>()
        val skips = MaintenanceSkips(
            "office",
            Work.ACCESS_WALK,
            { SkipLedger(ledger, 4) },
            observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    observed += event
                }
            },
            clock = clock,
        )

        fun skippedCount(): Int = observed.filterIsInstance<ObservedEvent.MaintenanceSkipped>().size
    }

    private fun warnCount(logs: LoggedEvents, ref: AggregateRef): Int =
        logs.events.count { it.level == Level.WARN && it.formattedMessage.contains(ref.toString()) }

    @Test
    fun `lost answer on attempt tells once in the same run and stays silent after refresh`(): Unit = runBlocking {
        val ref = type.ref("tenant", "lost-attempt")
        val f = Fixture(fixedClock)
        f.ledger.onInsert(InsertFate.Lost(StorageUnavailableException("lost answer")))
        LoggedEvents.of<MaintenanceSkips>().use { logs ->
            f.skips.attempt(ref) { throw StorageRefusedException("bad") }.assert().isFalse()
            f.ledger.inner.parked(parked, ref).assert().isNotNull()
            f.skippedCount().assert().isEqualTo(1)
            warnCount(logs, ref).assert().isEqualTo(1)

            f.skips.refresh()
            f.skips.attempt(ref) { throw StorageRefusedException("bad") }.assert().isFalse()
            f.skippedCount().assert().isEqualTo(1)
            warnCount(logs, ref).assert().isEqualTo(1)
        }
    }

    @Test
    fun `lost answer on absent tells once in the same run and stays silent after refresh`(): Unit = runBlocking {
        val ref = type.ref("tenant", "lost-absent")
        val f = Fixture(fixedClock)
        f.ledger.onInsert(InsertFate.Lost(StorageUnavailableException("lost answer")))
        LoggedEvents.of<MaintenanceSkips>().use { logs ->
            f.skips.absent(ref).assert().isTrue()
            f.ledger.inner.parked(parked, ref).assert().isNotNull()
            f.skippedCount().assert().isEqualTo(1)
            warnCount(logs, ref).assert().isEqualTo(1)

            f.skips.refresh()
            f.skips.absent(ref).assert().isTrue()
            f.skippedCount().assert().isEqualTo(1)
            warnCount(logs, ref).assert().isEqualTo(1)
        }
    }

    @Test
    fun `outage hiding second insert tells once on the next run and keeps original failedAt`(): Unit = runBlocking {
        val ref = type.ref("tenant", "outage-insert")
        val f = Fixture(fixedClock)
        f.ledger.onInsert(
            InsertFate.Lost(StorageUnavailableException("lost")),
            InsertFate.Refused(StorageUnavailableException("still down")),
        )
        LoggedEvents.of<MaintenanceSkips>().use { logs ->
            assertThrows<StorageUnavailableException> {
                runBlocking { f.skips.attempt(ref) { throw StorageRefusedException("bad") } }
            }
            val first = f.ledger.inner.parked(parked, ref)!!
            f.skippedCount().assert().isEqualTo(0)
            warnCount(logs, ref).assert().isEqualTo(0)

            f.skips.refresh()
            f.skips.attempt(ref) { throw StorageRefusedException("bad") }.assert().isFalse()
            f.ledger.inner.parked(parked, ref)!!.failedAt.assert().isEqualTo(first.failedAt)
            f.skippedCount().assert().isEqualTo(1)
            warnCount(logs, ref).assert().isEqualTo(1)

            f.skips.refresh()
            f.skips.attempt(ref) { throw StorageRefusedException("bad") }.assert().isFalse()
            f.skippedCount().assert().isEqualTo(1)
            warnCount(logs, ref).assert().isEqualTo(1)
        }
    }

    @Test
    fun `outage failing second read-back tells once on the next run`(): Unit = runBlocking {
        val ref = type.ref("tenant", "outage-read")
        val f = Fixture(fixedClock)
        f.ledger.onInsert(InsertFate.Lost(StorageUnavailableException("lost")))
        f.ledger.onRead(StorageUnavailableException("read failed"))
        LoggedEvents.of<MaintenanceSkips>().use { logs ->
            assertThrows<StorageUnavailableException> {
                runBlocking { f.skips.attempt(ref) { throw StorageRefusedException("bad") } }
            }
            f.skippedCount().assert().isEqualTo(0)
            warnCount(logs, ref).assert().isEqualTo(0)

            f.skips.refresh()
            f.skips.attempt(ref) { throw StorageRefusedException("bad") }.assert().isFalse()
            f.skippedCount().assert().isEqualTo(1)
            warnCount(logs, ref).assert().isEqualTo(1)
        }
    }

    @Test
    fun `refused twice throws with nothing parked and next run parks and tells once`(): Unit = runBlocking {
        val ref = type.ref("tenant", "refused-twice")
        val f = Fixture(fixedClock)
        f.ledger.onInsert(
            InsertFate.Refused(StorageUnavailableException("down-1")),
            InsertFate.Refused(StorageUnavailableException("down-2")),
        )
        LoggedEvents.of<MaintenanceSkips>().use { logs ->
            assertThrows<StorageUnavailableException> {
                runBlocking { f.skips.attempt(ref) { throw StorageRefusedException("bad") } }
            }
            f.ledger.inner.parked(parked, ref).assert().isNull()
            f.skippedCount().assert().isEqualTo(0)
            warnCount(logs, ref).assert().isEqualTo(0)

            f.skips.refresh()
            f.skips.attempt(ref) { throw StorageRefusedException("bad") }.assert().isFalse()
            f.ledger.inner.parked(parked, ref).assert().isNotNull()
            f.skippedCount().assert().isEqualTo(1)
            warnCount(logs, ref).assert().isEqualTo(1)
        }
    }

    @Test
    fun `refused once succeeds on the immediate second try and tells once`(): Unit = runBlocking {
        val ref = type.ref("tenant", "refused-once")
        val f = Fixture(fixedClock)
        f.ledger.onInsert(InsertFate.Refused(StorageUnavailableException("transient")))
        LoggedEvents.of<MaintenanceSkips>().use { logs ->
            f.skips.attempt(ref) { throw StorageRefusedException("bad") }.assert().isFalse()
            f.ledger.inserts.get().assert().isEqualTo(2)
            f.ledger.inner.parked(parked, ref).assert().isNotNull()
            f.skippedCount().assert().isEqualTo(1)
            warnCount(logs, ref).assert().isEqualTo(1)
        }
    }

    @Test
    fun `another writer's entry stays silent before, after refusals, and at the same millisecond`(): Unit = runBlocking {
        val refStanding = type.ref("tenant", "other-standing")
        val refAfterRefusal = type.ref("tenant", "other-after-refusal")
        val refSameMs = type.ref("tenant", "other-same-ms")
        val f = Fixture(fixedClock)
        val sameReason = "It failed: ${StorageRefusedException::class.java.name}"
        ParkedAggregates(f.ledger.inner).park(
            ParkedAggregate.of(parked, refStanding, 0, 1, "by-other", fixedClock.millis() - 50),
        )
        ParkedAggregates(f.ledger.inner).park(
            ParkedAggregate.of(parked, refSameMs, 0, 1, sameReason, fixedClock.millis()),
        )
        LoggedEvents.of<MaintenanceSkips>().use { logs ->
            f.skips.attempt(refStanding) { throw StorageRefusedException("bad") }.assert().isFalse()
            f.ledger.inner.parked(parked, refStanding)!!.reason.assert().isEqualTo("by-other")
            warnCount(logs, refStanding).assert().isEqualTo(0)

            f.skips.attempt(refSameMs) { throw StorageRefusedException("bad") }.assert().isFalse()
            warnCount(logs, refSameMs).assert().isEqualTo(0)

            f.ledger.onInsert(
                InsertFate.Refused(StorageUnavailableException("down-1")),
                InsertFate.Refused(StorageUnavailableException("down-2")),
            )
            assertThrows<StorageUnavailableException> {
                runBlocking { f.skips.attempt(refAfterRefusal) { throw StorageRefusedException("bad") } }
            }
            ParkedAggregates(f.ledger.inner).park(
                ParkedAggregate.of(parked, refAfterRefusal, 0, 1, "by-other-later", fixedClock.millis() + 50),
            )
            f.skips.refresh()
            f.skips.attempt(refAfterRefusal) { throw StorageRefusedException("bad") }.assert().isFalse()
            f.ledger.inner.parked(parked, refAfterRefusal)!!.reason.assert().isEqualTo("by-other-later")
            warnCount(logs, refAfterRefusal).assert().isEqualTo(0)
            f.skippedCount().assert().isEqualTo(0)
        }
    }

    @Test
    fun `resolved after an outage with fixed clock re-parks with a distinct parkingId and tells once`(): Unit =
        runBlocking {
            val ref = type.ref("tenant", "resolved-during-outage")
            val f = Fixture(fixedClock)
            f.ledger.onInsert(
                InsertFate.Lost(StorageUnavailableException("lost")),
                InsertFate.Refused(StorageUnavailableException("still down")),
            )
            LoggedEvents.of<MaintenanceSkips>().use { logs ->
                assertThrows<StorageUnavailableException> {
                    runBlocking { f.skips.attempt(ref) { throw StorageRefusedException("bad") } }
                }
                val original = f.ledger.inner.parked(parked, ref)!!
                f.skips.skip(ref).assert().isTrue()
                f.ledger.inner.parked(parked, ref).assert().isNull()

                f.skips.refresh()
                f.skips.attempt(ref) { throw StorageRefusedException("bad") }.assert().isFalse()
                val reParked = f.ledger.inner.parked(parked, ref)!!
                reParked.parkingId.assert().isNotEqualTo(original.parkingId)
                reParked.failedAt.assert().isGreaterThan(original.failedAt)
                f.skippedCount().assert().isEqualTo(1)
                warnCount(logs, ref).assert().isEqualTo(1)
            }
        }

    @Test
    fun `cancellation and errors propagate unchanged in either try without retrying and tell on the next run`(): Unit =
        runBlocking {
            val throwables = listOf(
                CancellationException("cancelled"),
                OutOfMemoryError("oom"),
                NotImplementedError("todo"),
            )
            throwables.forEachIndexed { index, failure ->
                // First try throws directly.
                val ref1 = type.ref("tenant", "err-first-$index")
                val f1 = Fixture(fixedClock)
                f1.ledger.onInsert(InsertFate.Lost(failure))
                LoggedEvents.of<MaintenanceSkips>().use { logs ->
                    val caught = runCatching { f1.skips.attempt(ref1) { throw StorageRefusedException("bad") } }
                    caught.exceptionOrNull().assert().isSameAs(failure)
                    f1.ledger.inserts.get().assert().isEqualTo(1)
                    f1.skippedCount().assert().isEqualTo(0)
                    warnCount(logs, ref1).assert().isEqualTo(0)

                    f1.skips.refresh()
                    f1.skips.attempt(ref1) { throw StorageRefusedException("bad") }.assert().isFalse()
                    f1.skippedCount().assert().isEqualTo(1)
                    warnCount(logs, ref1).assert().isEqualTo(1)
                }

                // First try loses answer with Exception; second try throws cancellation/error.
                val ref2 = type.ref("tenant", "err-second-$index")
                val f2 = Fixture(fixedClock)
                f2.ledger.onInsert(
                    InsertFate.Lost(StorageUnavailableException("lost")),
                    InsertFate.Refused(failure),
                )
                LoggedEvents.of<MaintenanceSkips>().use { logs ->
                    val caught = runCatching { f2.skips.attempt(ref2) { throw StorageRefusedException("bad") } }
                    caught.exceptionOrNull().assert().isSameAs(failure)
                    f2.ledger.inserts.get().assert().isEqualTo(2)
                    f2.skippedCount().assert().isEqualTo(0)
                    warnCount(logs, ref2).assert().isEqualTo(0)

                    f2.skips.refresh()
                    f2.skips.attempt(ref2) { throw StorageRefusedException("bad") }.assert().isFalse()
                    f2.skippedCount().assert().isEqualTo(1)
                    warnCount(logs, ref2).assert().isEqualTo(1)
                }
            }
        }

    @Test
    fun `two concurrent parts parking the same aggregate tell once in all`(): Unit = runBlocking {
        val ref = type.ref("tenant", "concurrent-parts")
        val f = Fixture(fixedClock)
        val applied = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        f.ledger.onInsert(InsertFate.Gated(applied, release))
        LoggedEvents.of<MaintenanceSkips>().use { logs ->
            val first = async { f.skips.attemptPart(ref) { throw StorageRefusedException("bad") } }
            applied.await()
            val second = async { f.skips.attemptPart(ref) { throw StorageRefusedException("bad") } }
            second.await().assert().isFalse()
            release.complete(Unit)
            first.await().assert().isFalse()

            f.skippedCount().assert().isEqualTo(1)
            warnCount(logs, ref).assert().isEqualTo(1)
        }
    }
}
