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

import ch.qos.logback.classic.Level
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.snapshot.RebuildWaits
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent.AccessStamped.Cause
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The walks of a node that computes only a part of an aggregate's state, an event of it holding a field of a later
 * release: they leave that aggregate unstamped and the walk open where it is, its lease free, for a node that knows the
 * field to go on from there and complete it. When none takes it for a while, they stamp the rest, in as many runs as
 * that takes and without moving the walk, and from then on leave it alone.
 */
class PartialStateWalkTest : AccessWalkingFixtures() {
    data class Relocate(val department: String, val effective: String? = null)

    /** The later release's event, of the name [Moved] has in this one. */
    data class Relocated(val department: String, val effective: String? = null)

    private val later = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Relocate>(Creation.ALLOWED) { _, command ->
            Decision.events(Relocated(command.department, command.effective))
        }
        evolve<Relocated>("office.document.Moved") { department = it.effective ?: it.department }
        access(department) { it.department }
    }

    private val log = InMemoryEventLog(partitions = 1)
    private val ledger = InMemoryFailureLedger()

    private fun walkingOn(served: AggregateModel<*>, leases: LeaseStore = InMemoryLeaseStore()) = accessWalkingWithMembership(
        "office",
        LeaseGroup.of("service", "office"),
        if (served === model) "n-1" else "n-2",
        listOf(served),
        Kernel(log),
        { log },
        leases,
        options,
        observer = observer,
        time = walkTime,
        skips = MaintenanceSkips("office", Work.ACCESS_WALK, { SkipLedger(ledger, 1) }),
    )

    /** Appends without attributes, to [log], the stream of [id] a node of the later release committed. */
    private suspend fun relocated(id: String, effective: String?, log: InMemoryEventLog = this.log) {
        val written = InMemoryEventLog(partitions = 1)
        val ref = type.ref("tenant", id)
        Kernel(written).execute(
            later,
            Command("c-$id", "r-$id", ref, Relocate("legal", effective), scope = Scope("alice")),
        )
        log.append(written.read(ref).toList().single().copyWith(access = null))
    }

    private suspend fun AccessWalking.completes(): AccessWalk {
        repeat(MAX_RUNS) { if (walks()[type]?.completed != true) maintain() }
        return walks().getValue(type)
    }

    @Test
    fun `a walk leaves a partial aggregate unstamped, stamps the rest behind it, and a whole node completes it`():
        Unit = runBlocking {
        unstamped(log, listOf("d-1"), "legal")
        relocated("d-2", effective = "finance")
        unstamped(log, listOf("d-3"), "sales")
        val leases = InMemoryLeaseStore()
        val walking = walkingOn(model, leases)
        LoggedEvents.of<AccessWalking>().use { logged ->
            // It says that there is nothing more to do at once, and leaves the walk alone from then on.
            repeat(3) { walking.maintain().assert().isFalse() }
            logged.events.filter { "keeps its access attributes" in it.formattedMessage }.map { it.level }.assert()
                .containsExactly(Level.WARN)
            logged.events.single { "leaves " in it.formattedMessage }.let {
                it.level.assert().isEqualTo(Level.INFO)
                it.formattedMessage.assert().contains("d-2", "This node stamps the rest in 1m")
            }
        }
        val left = walking.walks().getValue(type)
        left.completed.assert().isFalse()
        walking.pending(type).assert().isTrue()
        left.walked.assert().isEqualTo(1)
        left.cursor.assert().isNotNull()
        // Both d-1 (before d-2) and d-3 (of the page of partial d-2) are stamped; only partial d-2 stays unstamped.
        listOf("d-1", "d-2", "d-3").map { history(log, it).single() }.assert()
            .containsExactly(access("legal"), null, access("sales"))
        // The lease is another node's to take.
        leases.owners(WALK_LEASE).assert().isEmpty()

        val walk = walkingOn(later, leases).completes()
        walk.completed.assert().isTrue()
        walk.walked.assert().isEqualTo(3)
        listOf("d-1", "d-2", "d-3").map { history(log, it).single() }.assert()
            .containsExactly(access("legal"), access("finance"), access("sales"))
    }

    @Test
    fun `with no node that knows the field left, a node tries ever less often, and never completes the walk`(): Unit =
        runBlocking {
            relocated("d-1", effective = "finance")
            val walking = walkingOn(model)
            LoggedEvents.of<AccessWalking>().use { logged ->
                repeat(6) {
                    walking.maintain()
                    walking.maintain()
                    walkTime += RebuildWaits.LONGEST
                }
                logged.leaves().assert().containsExactly(
                    Level.INFO to "1m",
                    Level.INFO to "2m",
                    Level.INFO to "4m",
                    Level.INFO to "8m",
                    Level.WARN to "15m",
                    Level.WARN to "15m",
                )
            }
            walking.walks().getValue(type).completed.assert().isFalse()
            history(log, "d-1").assert().isEqualTo(listOf(null))
            // A node that stops forgets its waits.
            walking.stopWithMembership()
            walking.maintain()
            walking.walks().getValue(type).walked.assert().isEqualTo(0)
        }

    @Test
    fun `an aggregate a later release commits to while its page is walked stops the walk too, before the page`(): Unit =
        runBlocking {
            unstamped(log, listOf("d-1"), "legal")
            val leases = InMemoryLeaseStore()
            val walking = walkingOn(model, leases)
            val targeted = ArrayList<AccessStamp>()
            val index = object : AccessStamps {
                override suspend fun stamp(stamp: AccessStamp): Int {
                    if (targeted.isEmpty()) {
                        val command =
                            Command("c-2", "r-2", stamp.ref, Relocate("legal", "finance"), scope = Scope("alice"))
                        Kernel(log).execute(later, command)
                    }
                    targeted += stamp
                    return 1
                }
            }
            walking.target(type, index)
            walking.maintain().assert().isFalse()
            // Stamped as of the version the page held, and the page not recorded.
            targeted.map { it.asOf }.assert().containsExactly(1)
            walking.walks().getValue(type).let {
                it.completed.assert().isFalse()
                it.walked.assert().isEqualTo(0)
            }

            walkingOn(later, leases).completes().completed.assert().isTrue()
            history(log, "d-1").assert().isEqualTo(List(2) { access("finance") })
        }

    @Test
    fun `a node that knows the field stamps what another left, as a catch-up`(): Unit = runBlocking {
        relocated("d-1", effective = "finance")
        val ref = type.ref("tenant", "d-1")
        assertThrows<PartialStateAccessException> {
            runBlocking { walkingOn(model).stampCurrent(model, ref, Cause.CATCH_UP) }
        }
        walkingOn(later).stampCurrent(later, ref, Cause.CATCH_UP)
        history(log, "d-1").assert().isEqualTo(listOf(access("finance")))
    }

    @Test
    fun `a parked aggregate this node knows a part of stays parked after its walk and a retry here`(): Unit = runBlocking {
        relocated("d-1", effective = "finance")
        val ref = type.ref("tenant", "d-1")
        val parked = SubscriptionId("office", MaintenanceSkips.ACCESS_WALK)
        ParkedAggregates(ledger).park(ParkedAggregate.of(parked, ref, 0, 1, "skipped", 1))
        val walking = walkingOn(model)
        walking.completes().completed.assert().isFalse()
        ledger.parked(parked, ref).assert().isNotNull()
        walking.retry(ref).assert().isFalse()
        ledger.parked(parked, ref).assert().isNotNull()

        walkingOn(later).retry(ref).assert().isTrue()
        ledger.parked(parked, ref).assert().isNull()
        history(log, "d-1").assert().isEqualTo(listOf(access("finance")))
    }

    /** How each line that leaves a walk to another node is logged, and how long it says this node waits. */
    private fun LoggedEvents.leaves(): List<Pair<Level, String>> = events.filter { "leaves " in it.formattedMessage }
        .map { it.level to checkNotNull(WAIT.find(it.formattedMessage)).groupValues[1] }

    /** The leases of the nodes: [asked] each time one asks for the walk's; [refused], one that is lost on its renewal. */
    private class Leases(private val held: LeaseStore) : LeaseStore by held {
        var asked = 0
        var refused = false

        override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? {
            if (group == WALK_LEASE) asked++
            return held.acquire(group, partition, owner, ttl)
        }

        override suspend fun renew(
            group: LeaseGroup,
            partitions: Collection<Int>,
            owner: String,
            ttl: Duration,
        ): List<Lease> = if (refused) emptyList() else held.renew(group, partitions, owner, ttl)
    }

    /**
     * A history of `d-1` to the last of [aggregates], [partial] of them moved by the later release with a field this one
     * does not know, walked by nodes whose runs turn a page of one aggregate each: a page read passes a run's time.
     */
    private inner class Rollout(private val aggregates: Int, private val partial: Set<Int> = setOf(2)) {
        private val clock = TestClock()
        val log = InMemoryEventLog(partitions = 1)
        val leases = Leases(InMemoryLeaseStore(clock))

        /** The pages this release's node read, each by the aggregates it held. */
        val pages = ArrayList<List<String>>()

        /** The aggregate whose history the log store does not read. */
        var unread: String? = null

        val older = node("n-1", model, paged(pages))

        private fun paged(turned: MutableList<List<String>>): EventLog = object : WalkLog(log) {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                if (ref.id == unread) {
                    flow { throw StorageUnavailableException("The log store is down.") }
                } else {
                    log.read(ref, fromVersion, toVersion)
                }

            override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
                super.aggregates(type, after, limit).also { page ->
                    walkTime += 2.seconds
                    turned.add(page.refs.map { it.id })
                }
        }

        private fun node(id: String, served: AggregateModel<*>, over: EventLog) = accessWalkingWithMembership(
            "office",
            LeaseGroup.of("service", "office"),
            id,
            listOf(served),
            Kernel(over),
            { over },
            leases,
            AccessStampOptions(walkBatch = 1, walkRate = 1_000_000, interval = 1.seconds, memberTtl = 24.hours),
            observer = observer,
            time = walkTime,
        )

        /** A node of the later release, which computes every state whole. */
        fun newer() = node("n-2", later, paged(ArrayList()))

        suspend fun commits() = (1..aggregates).forEach { at ->
            if (at in partial) relocated("d-$at", "finance", log) else unstamped(log, listOf("d-$at"), "legal")
        }

        /** The nodes that hold a lease are gone, and it expires. */
        fun leasesExpire() = clock.advance(options.leaseTtl + 1.seconds)

        suspend fun walk(): AccessWalk = checkNotNull(log.accessWalks.walk(type))

        suspend fun leaseIsFree() = leases.owners(WALK_LEASE).assert().isEmpty()

        /** The walk's record stays before the first partial aggregate, uncompleted. */
        suspend fun staysBeforeThePartial() = walk().let {
            it.cursor.assert().isEqualTo(AggregatePage.cursorOf(type.ref("tenant", "d-1")))
            it.walked.assert().isEqualTo(1)
            it.completed.assert().isFalse()
        }

        /** Runs [older] until it left the walk to another node, and once more: it does nothing meanwhile. */
        suspend fun offers() {
            older.maintain().assert().isTrue()
            older.maintain().assert().isFalse()
            val read = pages.size
            older.maintain().assert().isFalse()
            pages.assert().hasSize(read)
        }

        /** The first wait passes, and [older] stamps the rest, one run after another, until it is done with the walk. */
        suspend fun scans() {
            walkTime += RebuildWaits.FIRST
            while (older.maintain()) continue
        }

        /** Each aggregate is stamped, a partial one by a node of the later release alone ([whole]). */
        fun stamped(whole: Boolean) = (1..aggregates).forEach { at ->
            val expected = if (at !in partial) access("legal") else access("finance").takeIf { whole }
            history(log, "d-$at").assert().describedAs("d-$at").isEqualTo(listOf(expected))
        }

        /** A node of the later release goes on from the stored cursor, over each partial aggregate, to the end. */
        suspend fun completesOn(node: AccessWalking) {
            repeat(MAX_RUNS) { if (!walk().completed) node.maintain() }
            walk().completed.assert().isTrue()
            walk().walked.assert().isEqualTo(aggregates.toLong())
            stamped(whole = true)
        }
    }

    /** Where this release's node is with a walk when one of the later release takes it. */
    private enum class TakenOver { OFFERED, SCANNING, DONE }

    @Test
    fun `after its offer a node stamps what is behind a partial aggregate over many runs, each page once, moving no cursor`():
        Unit = runBlocking {
        val rollout = Rollout(aggregates = 8)
        rollout.commits()
        rollout.offers()
        rollout.leaseIsFree()
        rollout.staysBeforeThePartial()

        walkTime += RebuildWaits.FIRST
        for (at in 3..8) {
            // A run whose time is up has more to do at once.
            rollout.older.maintain().assert().isTrue()
            rollout.pages.last().assert().containsExactly("d-$at")
            rollout.staysBeforeThePartial()
        }
        rollout.older.maintain().assert().isFalse()
        rollout.leaseIsFree()
        rollout.staysBeforeThePartial()
        rollout.pages.assert().isEqualTo((1..8).map { listOf("d-$it") }.plusElement(emptyList()))
        rollout.stamped(whole = false)
    }

    @Test
    fun `a node that computes whole states takes the walk over during the offer, after a scan cut short, and once it is done`():
        Unit = runBlocking {
        for (at in TakenOver.entries) {
            val rollout = Rollout(aggregates = 6)
            rollout.commits()
            rollout.offers()
            when (at) {
                TakenOver.OFFERED -> Unit
                TakenOver.SCANNING -> {
                    walkTime += RebuildWaits.FIRST
                    rollout.older.maintain().assert().isTrue()
                    // The node ends here, its lease held.
                    rollout.leasesExpire()
                }
                TakenOver.DONE -> rollout.scans()
            }
            rollout.staysBeforeThePartial()
            rollout.completesOn(rollout.newer())
        }
    }

    @Test
    fun `a walk another node took past the partial aggregate is walked on as any other, at once`(): Unit = runBlocking {
        for (scanning in listOf(false, true)) {
            val rollout = Rollout(aggregates = 6)
            rollout.commits()
            rollout.offers()
            if (scanning) {
                walkTime += RebuildWaits.FIRST
                rollout.older.maintain().assert().isTrue()
                rollout.leasesExpire()
            }
            // It stamps the partial aggregate, records the page and dies.
            rollout.newer().maintain().assert().isTrue()
            rollout.walk().walked.assert().isEqualTo(2)
            rollout.leasesExpire()
            rollout.pages.clear()

            rollout.completesOn(rollout.older)
            rollout.pages.first().assert().containsExactly("d-3")
        }
    }

    @Test
    fun `a scan goes on where it was past another partial aggregate, a failing store and a lost lease, and offers no more`():
        Unit = runBlocking {
        val rollout = Rollout(aggregates = 6, partial = setOf(2, 4))
        rollout.commits()
        LoggedEvents.of<AccessWalking>().use { logged ->
            rollout.offers()
            walkTime += RebuildWaits.FIRST
            // d-3, then d-4, which this node computes a part of too.
            repeat(2) { rollout.older.maintain().assert().isTrue() }

            rollout.unread = "d-5"
            assertThrows<StorageUnavailableException> { rollout.older.maintain() }
            rollout.unread = null
            rollout.older.maintain().assert().isTrue()

            rollout.leases.refused = true
            rollout.older.maintain().assert().isFalse()
            rollout.leases.refused = false
            rollout.older.maintain().assert().isTrue()

            rollout.older.maintain().assert().isFalse()
            logged.leaves().assert().containsExactly(Level.INFO to "1m", Level.INFO to "2m")
        }
        val read = listOf("d-1", "d-2", "d-3", "d-4", "d-5", "d-5", "d-6", "d-6").map { listOf(it) }
        rollout.pages.assert().isEqualTo(read.plusElement(emptyList()))
        rollout.staysBeforeThePartial()
        rollout.stamped(whole = false)
    }

    @Test
    fun `a node done with a walk only says so again, ever less often, and takes neither its lease nor a page`(): Unit =
        runBlocking {
            val rollout = Rollout(aggregates = 4)
            rollout.commits()
            LoggedEvents.of<AccessWalking>().use { logged ->
                rollout.offers()
                rollout.scans()
                val (asked, read) = rollout.leases.asked to rollout.pages.size
                repeat(4) {
                    walkTime += RebuildWaits.LONGEST
                    repeat(2) { rollout.older.maintain().assert().isFalse() }
                }
                rollout.leases.asked.assert().isEqualTo(asked)
                rollout.pages.assert().hasSize(read)
                logged.leaves().assert().containsExactly(
                    Level.INFO to "1m",
                    Level.INFO to "2m",
                    Level.INFO to "4m",
                    Level.INFO to "8m",
                    Level.WARN to "15m",
                    Level.WARN to "15m",
                )
                logged.messages.last().assert().contains("The rest is stamped")
                logged.messages.last().assert().contains("Moved:${Moved::class.java.name}.effective")
            }
            rollout.staysBeforeThePartial()
            rollout.older.pending(type).assert().isTrue()
        }

    @Test
    fun `each time a node of another schema came and went after a walk was scanned to its end, the walk is claimed again`():
        Unit = runBlocking {
        val rollout = Rollout(aggregates = 3)
        rollout.commits()
        repeat(3) { time ->
            rollout.offers()
            rollout.scans()
            rollout.walk().epoch.assert().isEqualTo(time + 1)

            rollout.leases.heartbeat(
                "service",
                "n-0",
                "n-0",
                30.seconds,
                setOf(ModelMembership.groupOf(type, 1, "department:integer")),
                MEMBERS,
            )
            rollout.older.maintain().assert().isFalse()
            rollout.walk().crossings.assert().isEqualTo(1)
            // What it left behind, the next walk stamps, on its first page.
            val left = "a-${9 - time}"
            unstamped(rollout.log, listOf(left), "sales")
            rollout.leases.leave("service", "n-0", MEMBERS)
            rollout.older.maintain().assert().isTrue()
            rollout.walk().let {
                it.epoch.assert().isEqualTo(time + 2)
                it.crossings.assert().isEqualTo(0)
            }
            history(rollout.log, left).assert().containsExactly(access("sales"))
            // Past those it left before, to the one before the partial one.
            repeat(time) { rollout.older.maintain().assert().isTrue() }
        }
    }

    private companion object {
        const val MAX_RUNS = 10
        const val MEMBERS = "office#model"
        val WALK_LEASE: LeaseGroup = LeaseGroup.of("service", "office#access-walk/document")

        /** The wait a line that leaves a walk to another node ends its sentence with. */
        val WAIT = Regex(" in (\\d+m)\\.")
    }
}
