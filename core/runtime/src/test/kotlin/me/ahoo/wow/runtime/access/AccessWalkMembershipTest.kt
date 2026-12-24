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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.clockOf
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A node's membership in the access walks means that it is alive (#7452): it is heartbeated on a timer of its own from
 * [AccessWalking.enter] until the node stops, so a node of another schema does not take the only node of the recorded
 * schema for gone while that node sits inside one store call longer than the membership's TTL, and the walk of the new
 * schema starts once the old node stopped, over heads that include what it committed.
 */
@OptIn(ExperimentalCoroutinesApi::class) // The lease store's clock and the walks' time are the scheduler's.
class AccessWalkMembershipTest : AccessWalkingFixtures() {
    /** The defaults' interval and TTLs (5 s, 30 s, 30 s); pages of two, no pace. */
    private val defaults = AccessStampOptions(walkBatch = 2, walkRate = 1_000_000)

    /** The document of the fixtures, its department derived in upper case, at revision 2: another access schema. */
    private val raised = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
        access(department) { it.department?.uppercase() }
        accessRevision(2)
    }

    /** The document of the fixtures at revision 2, which derives `sales` as `eng` and `eng` as `sales`. */
    private val swapped = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
        access(department) {
            when (it.department) {
                "sales" -> "eng"
                "eng" -> "sales"
                else -> it.department
            }
        }
        accessRevision(2)
    }

    /** A lease store on the test's virtual time, so the memberships expire as the test's delays pass. */
    private fun TestScope.leases(): LeaseStore = InMemoryLeaseStore(clockOf { testScheduler.currentTime })

    /** [leases], whose heartbeats run [during] before they are written, counting them. */
    private class HookedLeases(private val leases: LeaseStore) : LeaseStore by leases {
        val heartbeats = AtomicInteger()
        var during: suspend (Int) -> Unit = {}

        override suspend fun heartbeat(
            service: String,
            node: String,
            address: String,
            ttl: Duration,
            groups: Set<String>,
            membership: String,
        ): Member {
            during(heartbeats.incrementAndGet())
            return leases.heartbeat(service, node, address, ttl, groups, membership)
        }
    }

    /** A node of [model] on the test's virtual time, as its lease store is. */
    private fun TestScope.node(log: EventLog, model: AggregateModel<*>, node: String, leases: LeaseStore) =
        AccessWalking(
            "office", LeaseGroup.of("service", "office"), node, listOf(model), Kernel(log), { log }, leases, defaults,
            time = testScheduler.timeSource,
        )

    /** Commits version [version] of d-1, moved to [department], as a node of [model] does; the entry followers read. */
    private suspend fun commit(
        log: InMemoryEventLog,
        model: AggregateModel<*>,
        version: Int,
        department: String,
    ): LogEntry {
        val ref = type.ref("tenant", "d-1")
        Kernel(log).execute(model, Command("c-$version", "r-$version", ref, Move(department), scope = Scope("alice")))
        return log.readEntries(ref, version).toList().single()
    }

    private suspend fun LeaseStore.nodes() = members("service", "office#access").map { it.node }

    @Test
    fun `the only node of the recorded schema keeps its walk through one store call longer than the membership's TTL`() =
        runTest(timeout = 1.minutes) {
            val leases = leases()
            val log = InMemoryEventLog()
            unstamped(log, listOf("d-1", "d-2"), "sales", "legal")
            val earlier = node(log, model, "n-1", leases)
            earlier.enter(backgroundScope)
            earlier.maintain()
            val recorded = log.walk(type)!!
            recorded.schema.assert().isEqualTo(AccessSchema.of(model))
            val later = node(log, raised, "n-2", leases)
            later.enter(backgroundScope)
            later.maintain()
            log.walk(type).assert().isEqualTo(recorded)

            // n-1 sits inside one store call (a command's append, say) for 35 s; n-2 runs a round every interval.
            repeat(7) {
                delay(defaults.interval)
                later.maintain()
            }
            // n-1 was a member throughout: its schema's walk stays.
            log.walk(type).assert().isEqualTo(recorded)

            // n-1's call returns: its command commits d-1's next stream with its own schema's attributes.
            val ref = type.ref("tenant", "d-1")
            Kernel(log).execute(model, Command("c-late", "r-late", ref, Move("hr"), scope = Scope("alice")))
            // The deployment ends: n-1 stops, and once its membership expired n-2 claims the walk over heads that reach
            // that stream.
            earlier.stop()
            later.maintain()
            log.walk(type).assert().isEqualTo(recorded)
            delay(defaults.memberTtl)
            later.maintain()
            log.walk(type)!!.let {
                it.schema.assert().isEqualTo(AccessSchema.of(raised))
                it.completed.assert().isTrue()
            }
            history(log, "d-1").toSet().assert().containsExactly(access("HR"))
            history(log, "d-2").toSet().assert().containsExactly(access("LEGAL"))
            later.stop()
        }

    @Test
    fun `a heartbeat that fails is logged, and the next one keeps the membership`() = runTest(timeout = 1.minutes) {
        val leases = HookedLeases(leases())
        val walking = node(InMemoryEventLog(), model, "n-1", leases)
        // The enter's heartbeat passes; the timer's first one fails, its second one is written.
        leases.during = { if (it == 2) error("The lease store is down.") }
        walking.enter(backgroundScope)
        delay(defaults.memberTtl + defaults.interval)
        leases.heartbeats.get().assert().isGreaterThanOrEqualTo(4)
        leases.nodes().assert().containsExactly("n-1")
        walking.stop()
        delay(defaults.memberTtl)
        leases.nodes().assert().isEmpty()
    }

    @Test
    fun `a stop ends a heartbeat under way, so none is written after it and the membership expires`() =
        runTest(timeout = 1.minutes) {
            val leases = HookedLeases(leases())
            val walking = node(InMemoryEventLog(), model, "n-1", leases)
            // The timer's first heartbeat waits on a store that does not answer until the stop is over.
            val answered = CompletableDeferred<Unit>()
            val waiting = CompletableDeferred<Unit>()
            leases.during = {
                if (it == 2) {
                    waiting.complete(Unit)
                    answered.await()
                }
            }
            walking.enter(backgroundScope)
            waiting.await()
            walking.stop()
            answered.complete(Unit)
            leases.nodes().assert().containsExactly("n-1")
            delay(defaults.memberTtl)
            leases.heartbeats.get().assert().isEqualTo(2)
            leases.nodes().assert().isEmpty()
        }

    @Test
    fun `every node that stays sees one of another schema that came back between two of its runs`() =
        runTest(timeout = 1.minutes) {
            // How many runs of each node come before the last commit.
            for (runs in 0..8) {
                val leases = leases()
                val log = InMemoryEventLog()
                val staying = listOf("n-1", "n-2").map { node(log, swapped, it, leases) }
                val rounds: suspend (Int) -> Unit = { times ->
                    repeat(times) {
                        delay(defaults.interval)
                        staying.forEach { it.maintain() }
                    }
                }
                val follower = AccessStamping("office", listOf(swapped), Kernel(log), { log }, defaults, staying[1])
                    .subscription
                val follow: suspend (LogEntry) -> Unit =
                    { follower.handle(follower.decoder.decode(it.stream, it.position, null)) }
                staying.forEach { it.enter(backgroundScope) }
                follow(commit(log, swapped, 1, "eng"))
                rounds(8)
                // Its looks at the members alone, none of them of another schema, leave the walk as it is.
                delay(defaults.memberTtl)
                staying.forEach { it.unsettled(type).assert().isFalse() }

                // Only n-1 runs while the other node is up, which commits and stops.
                val earlier = node(log, model, "n-3", leases)
                earlier.enter(backgroundScope)
                staying[0].maintain()
                follow(commit(log, model, 2, "sales"))
                earlier.stop()
                rounds(runs)
                follow(commit(log, swapped, 3, "eng"))
                rounds(8)
                staying.forEach { it.pending(type).assert().isFalse() }
                history(log, "d-1").assert().describedAs("$runs runs").isEqualTo(List(3) { access("sales") })
                staying.forEach { it.stop() }
            }
        }

    @Test
    fun `a node sees one of another schema that came and went while one of its runs took long`() =
        runTest(timeout = 1.minutes) {
            val leases = leases()
            val log = InMemoryEventLog()
            unstamped(log, listOf("d-1", "d-2"), "sales")
            // The second page of the walk takes a minute, d-1 stamped by then.
            var pages = 0
            val slow = object : EventLog by log, AccessWalks by log {
                override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage {
                    if (++pages == 2) delay(60.seconds)
                    return log.aggregates(type, after, limit)
                }
            }
            val staying = node(slow, swapped, "n-1", leases)
            staying.enter(backgroundScope)
            val run = async { staying.maintain() }
            delay(defaults.interval)
            history(log, "d-1").assert().containsExactly(access("eng"))
            val earlier = node(log, model, "n-2", leases)
            earlier.enter(backgroundScope)
            commit(log, model, 2, "sales")
            earlier.stop()
            run.await()
            leases.nodes().assert().containsExactly("n-1")
            staying.pending(type).assert().isTrue()
            repeat(3) {
                delay(defaults.interval)
                staying.maintain()
            }
            staying.pending(type).assert().isFalse()
            history(log, "d-1").assert().containsExactly(access("eng"), access("eng"))
            staying.stop()
        }

    @Test
    fun `a look at the members that answers after the last node of another schema was gone starts no further walk`() =
        runTest(timeout = 1.minutes) {
            // Whether the node that looks completed its own schema's walk before the other came, or is to claim it.
            for (walked in listOf(false, true)) {
                val inner = leases()
                // The members as they were 8 s before, once it is set.
                var late = false
                val leases = object : LeaseStore by inner {
                    override suspend fun members(service: String, membership: String): List<Member> {
                        val members = inner.members(service, membership)
                        if (late) {
                            late = false
                            delay(8.seconds)
                        }
                        return members
                    }
                }
                val log = InMemoryEventLog()
                var claims = 0
                val counted = object : EventLog by log, AccessWalks by log {
                    override suspend fun claim(type: AggregateType, walk: AccessWalk, expected: String?): Boolean =
                        log.claim(type, walk, expected).also { claims++ }
                }
                commit(log, model, 1, "sales")
                val later = node(counted, swapped, "n-2", leases)
                later.enter(backgroundScope)
                val earlier = node(log, model, "n-1", leases)
                (if (walked) later else earlier).maintain()
                delay(1.seconds)
                earlier.enter(backgroundScope)
                commit(log, model, 2, "sales")
                earlier.stop()
                later.maintain()
                // n-1 is a member until 31 s, and n-2 looks at 30 s.
                delay(28.seconds)
                late = true
                delay(6.seconds)
                late = false
                claims = 0
                later.maintain()
                delay(4.seconds)
                repeat(2) { later.maintain() }
                claims.assert().describedAs("walked before: $walked").isEqualTo(1)
                later.pending(type).assert().isFalse()
                history(log, "d-1").assert().containsExactly(access("eng"), access("eng"))
                later.stop()
            }
        }

    @Test
    fun `a node that saw one of another schema before its first run claims the walk it then reads again`() =
        runTest(timeout = 1.minutes) {
            val leases = leases()
            val log = InMemoryEventLog()
            commit(log, swapped, 1, "sales")
            node(log, swapped, "n-1", leases).maintain()
            history(log, "d-1").assert().containsExactly(access("eng"))
            val earlier = node(log, model, "n-0", leases)
            earlier.enter(backgroundScope)
            commit(log, model, 2, "sales")
            earlier.stop()
            // It joins for longer than n-0 stays a member.
            val later = node(log, swapped, "n-2", leases)
            later.enter(backgroundScope)
            delay(defaults.memberTtl + 1.seconds)
            leases.nodes().assert().containsExactly("n-2")
            later.maintain()
            later.pending(type).assert().isFalse()
            history(log, "d-1").assert().containsExactly(access("eng"), access("eng"))
            later.stop()
        }

    @Test
    fun `a look at the members that is not answered holds back no heartbeat, so the node stays a member`() =
        runTest(timeout = 1.minutes) {
            val inner = leases()
            val leases = HookedLeases(
                object : LeaseStore by inner {
                    override suspend fun members(service: String, membership: String): List<Member> =
                        awaitCancellation()
                },
            )
            val walking = node(InMemoryEventLog(), model, "n-1", leases)
            walking.enter(backgroundScope)
            repeat(9) {
                delay(defaults.memberTtl / 3)
                inner.nodes().assert().containsExactly("n-1")
            }
            delay(1.seconds)
            leases.heartbeats.get().assert().isEqualTo(10)
            walking.stop()
        }

    @Test
    fun `a stop joins an in-flight maintain loop before releasing walk leases (#8326)`() =
        runTest(timeout = 1.minutes) {
            val inner = leases()
            val entered = CompletableDeferred<Unit>()
            val releaseGate = CompletableDeferred<Unit>()
            val events = java.util.concurrent.CopyOnWriteArrayList<String>()
            val hooked = object : LeaseStore by inner {
                override suspend fun acquire(
                    group: LeaseGroup,
                    partition: Int,
                    owner: String,
                    ttl: Duration,
                ): me.ahoo.wow.spi.subscription.Lease? {
                    if (group.name.contains("#access-walk/")) {
                        entered.complete(Unit)
                        return kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            releaseGate.await()
                            inner.acquire(group, partition, owner, ttl).also {
                                events += "acquire-done"
                            }
                        }
                    }
                    return inner.acquire(group, partition, owner, ttl)
                }

                override suspend fun release(group: LeaseGroup, partition: Int, owner: String): Boolean {
                    if (group.name.contains("#access-walk/")) {
                        events += "release"
                    }
                    return inner.release(group, partition, owner)
                }
            }
            val log = InMemoryEventLog()
            unstamped(log, listOf("d-1"), "sales")
            val walking = node(log, model, "n-1", hooked)
            walking.enter(backgroundScope)
            walking.start(backgroundScope)
            entered.await()
            val stopping = async { walking.stop() }
            kotlinx.coroutines.yield()
            // stop() has not released leases yet because the in-flight maintain() loop has not joined.
            events.assert().isEmpty()
            releaseGate.complete(Unit)
            stopping.await()
            events.assert().containsExactly("acquire-done", "release")
            inner.acquire(
                LeaseGroup.of("service", "office#access-walk/${type.name}"),
                0,
                "n-2",
                defaults.leaseTtl
            ).assert().isNotNull()
        }
}
