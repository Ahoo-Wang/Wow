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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.ledger.UnreplayableHistoryException
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration

/**
 * An aggregate the walk cannot read: one whose history does not replay is parked under `wow.access.walk` and the walk
 * goes on; a read or a stamp that fails is skipped only when no retry changes it, and stops the run otherwise; an
 * operator retries or skips the parked one.
 */
class AccessWalkSkipsTest : AccessWalkingFixtures() {
    private val ledger = InMemoryFailureLedger()
    private val parked = SubscriptionId("office", MaintenanceSkips.ACCESS_WALK)
    private val poisoned = type.ref("tenant", "b")
    private val classification = FailureClassification.DEFAULT

    /** The document as the walk reads it: a history moved to `poison` no longer replays, as after a broken upgrade. */
    private val reader = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> {
            check(it.department != POISON) { "No department is $POISON any more." }
            if (it.department == STOPPING) throw CancellationException("The node stops mid-replay.")
            department = it.department
        }
        access(department) { it.department }
    }

    /** [log], whose reads and stamps of `b` fail with [read] and [stamp] while they are set. */
    private class Faulty(val log: InMemoryEventLog) : EventLog by log, AccessWalks by log {
        var read: Exception? = null
        var stamp: Exception? = null

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
            val failure = read?.takeIf { ref.id == "b" } ?: return log.read(ref, fromVersion, toVersion)
            return flow { throw failure }
        }

        override suspend fun stamp(stamp: AccessStamp): Int {
            this.stamp?.takeIf { stamp.ref.id == "b" }?.let { throw it }
            return log.stamp(stamp)
        }
    }

    private fun walkingOf(log: EventLog, read: Boolean = true) = AccessWalking(
        "office",
        LeaseGroup.of("service", "office"),
        "n-1",
        listOf(if (read) model else reader),
        Kernel(log),
        { log },
        InMemoryLeaseStore(),
        options,
        observer = observer,
        skips = MaintenanceSkips("office", Work.ACCESS_WALK, { SkipLedger(ledger, 4) }, classification, observer),
        time = walkTime,
    )

    private fun completed(walking: AccessWalking) = runBlocking {
        repeat(MAX_RUNS) { walking.maintain() }
        walking.walks().getValue(type)
    }

    private fun skipped() = observed.filterIsInstance<ObservedEvent.MaintenanceSkipped>()

    @Test
    fun `an aggregate whose history does not replay should be parked, and the walk should go on with the others`() {
        val log = InMemoryEventLog()
        unstamped(log, listOf("a"), "finance")
        unstamped(log, listOf("b"), "finance", POISON)
        unstamped(log, listOf("c"), "legal")

        val walk = completed(walkingOf(log, read = false))

        walk.completed.assert().isTrue()
        walk.walked.assert().isEqualTo(2L)
        history(log, "a").assert().containsExactly(access("finance"))
        history(log, "c").assert().containsExactly(access("legal"))
        // Never stamped: an events query under an access policy reads none of it (AccessQueryPolicy's `access` presence).
        history(log, "b").assert().containsExactly(null, null)
        val entry = runBlocking { ledger.parked(parked, poisoned) }!!
        entry.fromVersion.assert().isEqualTo(1)
        entry.reason.assert().startsWith("Its history did not replay: ").doesNotContain(POISON)
        skipped().map { it.type to it.work }.assert().containsExactly(type to Work.ACCESS_WALK)
        observed.filterIsInstance<ObservedEvent.AccessWalked>().sumOf { it.aggregates }.assert().isEqualTo(2)
    }

    @Test
    fun `a read or a stamp that a retry may change should stop the walk at the aggregate, parking nothing`() {
        val log = Faulty(InMemoryEventLog())
        unstamped(log.log, listOf("a", "b", "c"), "finance")
        val walking = walkingOf(log)
        log.read = StorageUnavailableException("The log store is down.")

        assertThrows<StorageUnavailableException> { runBlocking { walking.maintain() } }
        log.read = null
        log.stamp = IllegalStateException("A failure nothing classifies.")
        assertThrows<IllegalStateException> { runBlocking { walking.maintain() } }

        walking.walks().getValue(type).completed.assert().isFalse()
        runBlocking { ledger.count(parked, 10) }.assert().isZero()
        skipped().assert().isEmpty()
        log.stamp = null
        completed(walking).walked.assert().isEqualTo(3L)
        history(log.log, "b").assert().containsExactly(access("finance"))
    }

    @Test
    fun `a replay cancelled mid-way should stop the walk and park nothing`() {
        val log = InMemoryEventLog()
        unstamped(log, listOf("b"), "finance", STOPPING)
        val walking = walkingOf(log, read = false)

        assertThrows<CancellationException> { runBlocking { walking.maintain() } }

        walking.walks().getValue(type).completed.assert().isFalse()
        runBlocking { ledger.count(parked, 10) }.assert().isZero()
        skipped().assert().isEmpty()
    }

    @Test
    fun `a stamp refused for the aggregate's own data should be parked, and the walk should go on`() {
        val log = Faulty(InMemoryEventLog())
        unstamped(log.log, listOf("a", "b", "c"), "finance")
        log.stamp = StorageRefusedException("The stamp of b is larger than the store takes.")

        val walk = completed(walkingOf(log))

        walk.completed.assert().isTrue()
        walk.walked.assert().isEqualTo(2L)
        runBlocking { ledger.parked(parked, poisoned) }!!.reason.assert()
            .isEqualTo("It failed: me.ahoo.wow.spi.StorageRefusedException")
        skipped().assert().hasSize(1)
    }

    @Test
    fun `an operator's retry should stamp the aggregate once it reads, and resolve its entry`() {
        val log = InMemoryEventLog()
        unstamped(log, listOf("b"), "finance", POISON)
        completed(walkingOf(log, read = false))

        runBlocking { walkingOf(log, read = false).retry(poisoned) }.assert().isFalse()
        runBlocking { ledger.parked(parked, poisoned) != null }.assert().isTrue()
        history(log, "b").assert().containsExactly(null, null)

        // A deployment whose model reads the history again.
        runBlocking { walkingOf(log).retry(poisoned) }.assert().isTrue()
        runBlocking { ledger.parked(parked, poisoned) != null }.assert().isFalse()
        history(log, "b").assert().containsExactly(access(POISON), access(POISON))
    }

    @Test
    fun `an operator's skip should resolve the entry and leave the history unstamped`() {
        val log = InMemoryEventLog()
        unstamped(log, listOf("b"), "finance", POISON)
        val walking = walkingOf(log, read = false)
        completed(walking)

        runBlocking { checkNotNull(walking.skips).skip(poisoned) }.assert().isTrue()

        runBlocking { ledger.parked(parked, poisoned) != null }.assert().isFalse()
        history(log, "b").assert().containsExactly(null, null)
        skipped().assert().hasSize(1)
    }

    @Test
    fun `an operator's retry of a type the walk does not stamp, or of a walk without skips, should resolve nothing`() {
        val log = InMemoryEventLog()
        runBlocking { walkingOf(log).retry(AggregateType("office", "other").ref("tenant", "a")) }.assert().isFalse()
        val plain = AccessWalking(
            "office",
            LeaseGroup.of("service", "office"),
            "n-1",
            listOf(model),
            Kernel(log),
            { log },
            InMemoryLeaseStore(),
            options,
            time = walkTime,
        )
        runBlocking { plain.retry(poisoned) }.assert().isFalse()
    }

    @Test
    fun `a walk without skips should stop at an aggregate whose history does not replay, as it did`() {
        val log = InMemoryEventLog()
        unstamped(log, listOf("b"), "finance", POISON)
        val walking = AccessWalking(
            "office",
            LeaseGroup.of("service", "office"),
            "n-1",
            listOf(reader),
            Kernel(log),
            { log },
            InMemoryLeaseStore(),
            options,
            time = walkTime,
        )

        assertThrows<UnreplayableHistoryException> { runBlocking { walking.maintain() } }

        walking.walks().getValue(type).completed.assert().isFalse()
    }

    @Test
    fun `a batched target failure with skips isolates and parks only the unrecoverable aggregate`() {
        val log = InMemoryEventLog()
        unstamped(log, listOf("a", "b", "c"), "finance")
        val stampedRefs = ArrayList<String>()
        val target = object : AccessStamps {
            override suspend fun stamp(stamp: AccessStamp): Int = 0

            override suspend fun stampAll(stamps: List<AccessStamp>): Int {
                if (stamps.any { it.ref.id == "b" }) {
                    throw StorageRefusedException("bad mapping for b")
                }
                stampedRefs += stamps.map { it.ref.id }
                return stamps.size
            }
        }
        val walking = walkingOf(log)
        walking.target(type, target)

        val walk = completed(walking)
        walk.completed.assert().isTrue()
        stampedRefs.assert().containsExactlyInAnyOrder("a", "c")
        runBlocking { ledger.parked(parked, poisoned) != null }.assert().isTrue()
        runBlocking { ledger.parked(parked, type.ref("tenant", "a")) != null }.assert().isFalse()
    }

    @Test
    fun `a batched target failure that a retry gets past parks none, and the walk writes the page again`() {
        for (failure in listOf(StorageUnavailableException("down"), StorageTimeoutException(Duration.ofSeconds(1)))) {
            val log = InMemoryEventLog()
            unstamped(log, listOf("a", "b", "c"), "finance")
            val written = ArrayList<List<String>>()
            var failing = true
            val target = object : AccessStamps {
                override suspend fun stamp(stamp: AccessStamp): Int = 0

                override suspend fun stampAll(stamps: List<AccessStamp>): Int {
                    if (stamps.size > 1 && failing) throw failure
                    written += stamps.map { it.ref.id }
                    return stamps.size
                }
            }
            val walking = walkingOf(log)
            walking.target(type, target)

            assertThrows<Exception> { runBlocking { walking.maintain() } }.assert().isSameAs(failure)
            walking.walks().getValue(type).completed.assert().isFalse()
            failing = false
            completed(walking).walked.assert().isEqualTo(3)
            written.assert().containsExactly(listOf("a"), listOf("b", "c"))
            runBlocking { ledger.parked(parked, poisoned) != null }.assert().isFalse()
        }
    }

    @Test
    fun `a single-aggregate page target failure with skips parks the aggregate and completes the walk`() {
        val log = InMemoryEventLog()
        unstamped(log, listOf("b"), "finance")
        val target = object : AccessStamps {
            override suspend fun stamp(stamp: AccessStamp): Int = 0

            override suspend fun stampAll(stamps: List<AccessStamp>): Int {
                throw StorageRefusedException("bad mapping for single aggregate page")
            }
        }
        val walking = walkingOf(log)
        walking.target(type, target)

        val walk = completed(walking)
        walk.completed.assert().isTrue()
        runBlocking { ledger.parked(parked, poisoned) != null }.assert().isTrue()
    }

    @Test
    fun `an aggregate one store refuses stays parked though the next store of its history takes its stamps`() {
        val log = InMemoryEventLog()
        unstamped(log, listOf("b"), "legal")
        val taken = ArrayList<AggregateRef>()
        val walking = walkingOf(log)
        listOf<suspend () -> Int>({ throw StorageRefusedException("refused") }, { 1 }).forEach { stamps ->
            walking.target(
                type,
                object : AccessStamps {
                    override suspend fun stamp(stamp: AccessStamp): Int = stamps().also { taken += stamp.ref }
                },
            )
        }

        completed(walking)

        taken.assert().containsExactly(poisoned)
        runBlocking { ledger.parked(parked, poisoned) != null }.assert().isTrue()
        skipped().assert().hasSize(1)
    }

    @Test
    fun `a walk whose park applies and loses its answer across a ledger outage tells once on the next run`() {
        val log = InMemoryEventLog()
        unstamped(log, listOf("a"), "finance")
        unstamped(log, listOf("b"), "finance", POISON)
        unstamped(log, listOf("c"), "legal")
        var step = 0
        val unanswering = object : FailureLedger by ledger {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                if (before == null && after != null) {
                    when (step++) {
                        0 -> {
                            ledger.replace(null, after)
                            throw StorageUnavailableException("connection lost after park")
                        }
                        1 -> throw StorageUnavailableException("ledger still down")
                    }
                }
                return ledger.replace(before, after)
            }
        }
        val walking = AccessWalking(
            "office",
            LeaseGroup.of("service", "office"),
            "n-1",
            listOf(reader),
            Kernel(log),
            { log },
            InMemoryLeaseStore(),
            options,
            observer = observer,
            skips = MaintenanceSkips(
                "office",
                Work.ACCESS_WALK,
                { SkipLedger(unanswering, 4) },
                classification,
                observer,
            ),
            time = walkTime,
        )

        assertThrows<StorageUnavailableException> { runBlocking { walking.maintain() } }
        skipped().assert().isEmpty()

        val walk = completed(walking)
        walk.completed.assert().isTrue()
        walk.walked.assert().isEqualTo(2L)
        runBlocking { ledger.parked(parked, poisoned) != null }.assert().isTrue()
        skipped().map { it.type to it.work }.assert().containsExactly(type to Work.ACCESS_WALK)
    }

    private companion object {
        const val POISON = "poison"
        const val STOPPING = "stopping"
        const val MAX_RUNS = 4
    }
}
