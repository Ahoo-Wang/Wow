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

package me.ahoo.wow.runtime.access

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.ledger.UnreplayableHistoryException
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Non-contiguous log histories in [AccessWalking] and [AccessStamping] (#8758): a history with a skipped or duplicate
 * version is distinguished from an empty log, parked under `wow.access.walk` as unreplayable, not counted as walked,
 * kept parked on retry until repaired, and thrown by the follower's catch-up stamping instead of silently skipped.
 */
class AccessWalkGapTest : AccessWalkingFixtures() {
    private val ledger = InMemoryFailureLedger()
    private val parked = SubscriptionId("office", MaintenanceSkips.ACCESS_WALK)
    private val broken = type.ref("tenant", "b")

    /**
     * [log], whose reads of [broken] return [override] when non-null, and which can optionally include an extra
     * empty-log aggregate [ghost] in [aggregates].
     */
    private class BrokenWalkLog(
        val log: InMemoryEventLog,
        private val broken: AggregateRef,
        var override: List<EventStreamRecord>? = null,
        private val ghost: AggregateRef? = null,
    ) : EventLog by log, AccessWalks by log {
        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
            val served = override?.takeIf { ref == broken } ?: return log.read(ref, fromVersion, toVersion)
            return served.filter { it.version in fromVersion..toVersion }.asFlow()
        }

        override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage {
            val base = log.aggregates(type, after, limit)
            if (ghost == null || after != null) return base
            return AggregatePage((base.refs + ghost).distinct(), base.next)
        }
    }

    private fun walkingWithSkips(log: EventLog, skips: Boolean = true) = AccessWalking(
        "office",
        LeaseGroup.of("service", "office"),
        "n-1",
        listOf(model),
        Kernel(log),
        { log },
        InMemoryLeaseStore(),
        options,
        observer = observer,
        skips = MaintenanceSkips(
            "office",
            Work.ACCESS_WALK,
            { SkipLedger(ledger, 4) },
            FailureClassification.DEFAULT,
            observer,
        ).takeIf { skips },
        time = walkTime,
    )

    private fun completed(walking: AccessWalking) = runBlocking {
        repeat(MAX_RUNS) { walking.maintain() }
        walking.walks().getValue(type)
    }

    private fun skipped() = observed.filterIsInstance<ObservedEvent.MaintenanceSkipped>()

    @Test
    fun `access walk parks non-contiguous gap and duplicate histories, skips counting them, and completes healthy ones`():
        Unit = runBlocking {
        for ((label, transform) in listOf<Pair<String, (List<EventStreamRecord>) -> List<EventStreamRecord>>>(
            "missing v2" to { streams -> listOf(streams[0], streams[2]) },
            "duplicate v3" to { streams -> streams + streams[2] },
            "missing v1" to { streams -> listOf(streams[1], streams[2]) },
        )) {
            observed.clear()
            val runLedger = InMemoryFailureLedger()
            val backing = InMemoryEventLog()
            unstamped(backing, listOf("a"), "finance")
            unstamped(backing, listOf("b"), "finance", "secret-dept", "hr")
            unstamped(backing, listOf("c"), "legal")
            val full = backing.read(broken).toList()
            val log = BrokenWalkLog(backing, broken, override = transform(full))
            val walking = AccessWalking(
                "office",
                LeaseGroup.of("service", "office"),
                "n-1",
                listOf(model),
                Kernel(log),
                { log },
                InMemoryLeaseStore(),
                options,
                observer = observer,
                skips = MaintenanceSkips(
                    "office",
                    Work.ACCESS_WALK,
                    { SkipLedger(runLedger, 4) },
                    FailureClassification.DEFAULT,
                    observer,
                ),
                time = walkTime,
            )

            val walk = completed(walking)

            walk.completed.assert().describedAs(label).isTrue()
            walk.walked.assert().describedAs(label).isEqualTo(2L)
            history(backing, "a").assert().describedAs(label).containsExactly(access("finance"))
            history(backing, "c").assert().describedAs(label).containsExactly(access("legal"))
            history(backing, "b").assert().describedAs(label).containsExactly(null, null, null)
            val entry = runLedger.parked(parked, broken)!!
            entry.fromVersion.assert().isEqualTo(1)
            entry.reason.assert().describedAs(label)
                .startsWith("Its history did not replay: ")
                .contains("expected version")
                .doesNotContain("secret-dept")
            skipped().map { it.type to it.work }.assert().describedAs(label)
                .containsExactly(type to Work.ACCESS_WALK)
        }
    }

    @Test
    fun `access walk retry keeps non-contiguous aggregate parked until its log is repaired`(): Unit = runBlocking {
        val backing = InMemoryEventLog()
        unstamped(backing, listOf("b"), "finance", "secret-dept", "hr")
        val full = backing.read(broken).toList()
        val log = BrokenWalkLog(backing, broken, override = listOf(full[0], full[2]))
        val walking = walkingWithSkips(log)

        completed(walking)
        ledger.isParked(parked, broken).assert().isTrue()

        // Still broken: retry returns false and keeps the entry parked.
        walking.retry(broken).assert().isFalse()
        ledger.isParked(parked, broken).assert().isTrue()
        history(backing, "b").assert().containsExactly(null, null, null)

        // Repaired: retry stamps all streams and resolves the parked entry.
        log.override = null
        walking.retry(broken).assert().isTrue()
        ledger.isParked(parked, broken).assert().isFalse()
        history(backing, "b").assert().containsExactly(access("hr"), access("hr"), access("hr"))
    }

    @Test
    fun `access walk without skips fails on non-contiguous history and leaves walk unfinished`(): Unit = runBlocking {
        val backing = InMemoryEventLog()
        unstamped(backing, listOf("b"), "finance", "hr", "legal")
        val full = backing.read(broken).toList()
        val log = BrokenWalkLog(backing, broken, override = listOf(full[0], full[2]))
        val walking = walkingWithSkips(log, skips = false)

        assertThrows<UnreplayableHistoryException> { runBlocking { walking.maintain() } }

        walking.walks().getValue(type).completed.assert().isFalse()
    }

    @Test
    fun `follower catch-up stamping refuses non-contiguous history instead of silently ignoring it`(): Unit =
        runBlocking {
            val backing = InMemoryEventLog()
            unstamped(backing, listOf("b"), "finance", "hr", "legal")
            val full = backing.read(broken).toList()
            val log = BrokenWalkLog(backing, broken, override = listOf(full[0], full[2]))
            val walking = walkingWithSkips(log)
            // Complete a walk whose heads do not cover the follower's entry so AccessStamping invokes stampCurrent.
            val stamping = AccessStamping(
                "office",
                listOf(model),
                Kernel(log),
                { log },
                options,
                walking = walking,
                observer = observer,
                time = walkTime,
            )

            // Direct follower stampCurrent throws IllegalStateException rather than returning null.
            assertThrows<IllegalStateException> {
                runBlocking { walking.stampCurrent(model, broken, ObservedEvent.AccessStamped.Cause.CATCH_UP) }
            }
            // Same through AccessStamping's subscription handler when entry is past the walk's heads.
            val emptyLog = InMemoryEventLog()
            val completedWalkLog = BrokenWalkLog(emptyLog, broken, override = listOf(full[0], full[2]))
            val completedWalking = walkingWithSkips(completedWalkLog)
            // No walk claimed yet: simulate a completed walk with empty heads (as after migration) so covers() is false.
            emptyLog.serve(mapOf(type to AccessSchema.of(model)))
            emptyLog.append(full[0].copyWith(access = null))
            val follower = AccessStamping(
                "office",
                listOf(model),
                Kernel(completedWalkLog),
                { completedWalkLog },
                options,
                walking = completedWalking,
                observer = observer,
                time = walkTime,
            )
            // Advance walk so it is marked completed, then handle an unstamped entry after its heads.
            completedWalking.maintain()
            val entry = SubscribedEntry(full[2].copyWith(access = null), null, emptyList())
            assertThrows<IllegalStateException> {
                runBlocking { follower.subscription.handle(entry) }
            }
            stamping.toString().assert().isNotBlank()
        }

    @Test
    fun `control genuinely empty log in access walk is not parked`(): Unit = runBlocking {
        val backing = InMemoryEventLog()
        unstamped(backing, listOf("a"), "finance")
        val ghost = type.ref("tenant", "ghost")
        val log = BrokenWalkLog(backing, broken, override = null, ghost = ghost)
        val walking = walkingWithSkips(log)

        val walk = completed(walking)

        walk.completed.assert().isTrue()
        history(backing, "a").assert().containsExactly(access("finance"))
        ledger.count(parked, 10).assert().isZero()
        skipped().assert().isEmpty()
    }

    private companion object {
        const val MAX_RUNS = 4
    }
}
