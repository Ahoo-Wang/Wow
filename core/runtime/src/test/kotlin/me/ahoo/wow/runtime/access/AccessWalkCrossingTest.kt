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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Any walk of this node's schema (completed with `walked > 0` or in-flight) that sees a cluster member serving the
 * type under another schema stays pending from the crossing until a second walk completes once no member of another
 * schema remains (#7462).
 */
class AccessWalkCrossingTest : AccessWalkingFixtures() {
    private val schema = AccessSchema.of(model)
    private val members = "office#model"
    private val older = "department:integer"

    private suspend fun InMemoryLeaseStore.olderNode() = heartbeat(
        "service",
        "n-0",
        "n-0",
        30.seconds,
        setOf(ModelMembership.groupOf(type, 1, older)),
        members,
    )

    private fun stampedCount() = observed.filterIsInstance<ObservedEvent.AccessStamped>().size

    @Test
    fun `a completed walk with walked aggregates marks pending on crossing and runs a second walk once the older node leaves`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            unstamped(log, listOf("d-1", "d-2"), "sales", "legal")
            val walking = walking(log, leases)

            walking.maintain().assert().isFalse()
            log.accessWalks.walk(type)!!.let {
                it.completed.assert().isTrue()
                it.walked.assert().isEqualTo(2L)
            }
            walking.pending(type).assert().isFalse()

            // A delayed node of an older schema starts after the walk completed and appends an unstamped aggregate.
            leases.olderNode()
            unstamped(log, listOf("d-3"), "hr")
            walking.maintain().assert().isFalse()
            // From the crossing until the second walk completes, pending() is true (driving wow.access.walk.pending = 1).
            walking.pending(type).assert().isTrue()
            log.accessWalks.walk(type)!!.walked.assert().isEqualTo(2L)

            // Once the older node leaves, the next run re-claims over the new heads and walks all 3 aggregates.
            leases.leave("service", "n-0", members)
            walking.maintain().assert().isFalse()
            walking.pending(type).assert().isFalse()
            log.accessWalks.walk(type)!!.let {
                it.schema.assert().isEqualTo(schema)
                it.completed.assert().isTrue()
                it.walked.assert().isEqualTo(3L)
            }
            history(log, "d-3").assert().containsExactly(access("hr"))
        }

    @Test
    fun `an in-flight walk that was crossed is claimed again once the older node left, and nodes that start then finish it`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            val time = TestTimeSource()
            unstamped(log, listOf("d-1", "d-2", "d-3"), "sales")
            // A run walks a page of one aggregate, then its deadline passed.
            val stepping = object : WalkLog(log) {
                override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
                    super.aggregates(type, after, limit).also { time += 2.seconds }
            }
            fun node(id: String) = accessWalkingWithMembership(
                "office",
                LeaseGroup.of("service", "office"),
                id,
                listOf(model),
                Kernel(stepping),
                { stepping },
                leases,
                AccessStampOptions(walkBatch = 1, walkRate = 1_000_000, interval = 1.seconds),
                observer = observer,
                time = time,
            )

            val staying = node("n-1")
            staying.maintain().assert().isTrue()
            val crossed = log.accessWalks.walk(type)!!

            // While the walk is under way, an older node joins, appends an aggregate it has passed, is seen, and leaves.
            leases.olderNode()
            unstamped(log, listOf("d-0"), "hr")
            staying.maintain().assert().isTrue()
            leases.leave("service", "n-0", members)
            log.accessWalks.walk(type)!!.let {
                it.heads.assert().isEqualTo(crossed.heads)
                it.completed.assert().isFalse()
            }

            // The next run claims it again, over the heads by now, with an aggregate of the first left to walk.
            staying.maintain().assert().isTrue()
            log.accessWalks.walk(type)!!.let {
                it.schema.assert().isEqualTo(schema)
                it.heads.assert().isNotEqualTo(crossed.heads)
                it.walked.assert().isEqualTo(1L)
                it.completed.assert().isFalse()
            }
            staying.pending(type).assert().isTrue()

            // The node that saw the older one is replaced: its successor finishes the walk the log records.
            staying.stopWithMembership()
            val successor = node("n-2")
            repeat(4) { successor.maintain() }
            successor.pending(type).assert().isFalse()
            log.accessWalks.walk(type)!!.let {
                it.completed.assert().isTrue()
                it.walked.assert().isEqualTo(4L)
            }
            history(log, "d-0").assert().containsExactly(access("hr"))
        }

    @Test
    fun `a walk ends and reaches every aggregate though a node of another schema comes and goes faster than it walks`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            val time = TestTimeSource()
            val ids = (1..6).map { "d-$it" }
            unstamped(log, ids, "sales")
            var ended = 0
            // A run walks a page of one aggregate, then its deadline passed.
            val stepping = object : WalkLog(log) {
                override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
                    super.aggregates(type, after, limit).also { time += 2.seconds }

                override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean {
                    if (before != null && after.completed && !before.completed) ended++
                    return super.replace(type, before, after)
                }
            }
            val walking = walkingOf(
                stepping,
                leases,
                AccessStampOptions(walkBatch = 1, walkRate = 1_000_000, interval = 1.seconds, memberTtl = 1.hours),
                time,
            )
            walking.maintain().assert().isTrue()
            log.accessWalks.walk(type)!!.walked.assert().isEqualTo(1L)

            // It comes for one run and is gone for the next: the walk starts over once, then ends before it is repeated.
            suspend fun comesAndGoes(times: Int) = repeat(times) {
                leases.olderNode()
                walking.maintain()
                leases.leave("service", "n-0", members)
                walking.maintain()
                walking.pending(type).assert().isTrue()
            }
            comesAndGoes(1)
            log.accessWalks.walk(type)!!.walked.assert().isEqualTo(1L)
            comesAndGoes(3)
            ended.assert().isEqualTo(1)
            ids.forEach { history(log, it).assert().containsExactly(access("sales")) }

            // What it left meanwhile is walked once it stays away.
            unstamped(log, listOf("d-0"), "hr")
            comesAndGoes(6)
            repeat(12) { walking.maintain() }
            walking.pending(type).assert().isFalse()
            history(log, "d-0").assert().containsExactly(access("hr"))
        }

    @Test
    fun `of two nodes that saw a crossing after a completed walk, the second adopts the first's new walk`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            unstamped(log, listOf("d-1", "d-2"), "sales")
            val first = walking(log, leases)
            val second = accessWalkingWithMembership(
                "office",
                LeaseGroup.of("service", "office"),
                "n-2",
                listOf(model),
                Kernel(log),
                { log },
                leases,
                options,
                observer = observer,
                time = walkTime,
            )

            repeat(2) {
                first.maintain().assert().isFalse()
                second.maintain().assert().isFalse()
                walkTime += options.memberTtl
                first.membership.heartbeat()
                second.membership.heartbeat()
            }
            first.pending(type).assert().isFalse()
            second.pending(type).assert().isFalse()
            stampedCount().assert().isEqualTo(2)

            leases.olderNode()
            unstamped(log, listOf("d-3"), "hr")
            first.maintain().assert().isFalse()
            second.maintain().assert().isFalse()
            first.pending(type).assert().isTrue()
            second.pending(type).assert().isTrue()

            leases.leave("service", "n-0", members)
            first.maintain().assert().isFalse()
            second.maintain().assert().isFalse()
            first.pending(type).assert().isFalse()
            second.pending(type).assert().isFalse()
            log.accessWalks.walk(type)!!.walked.assert().isEqualTo(3L)
            second.ownWalk(type)!!.walked.assert().isEqualTo(3L)
            // First walked W1 (2) and W2 (3); second adopted W2 and did not claim W3.
            stampedCount().assert().isEqualTo(5)
        }

    @Test
    fun `a transient failure during reclaim keeps the type pending and succeeds on retry`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        val leases = InMemoryLeaseStore()
        unstamped(log, listOf("d-1"), "sales")
        var failClaim = false
        val flaky = object : WalkLog(log) {
            override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean {
                if (failClaim && before != null && after.epoch > before.epoch) {
                    throw StorageUnavailableException("temporarily unavailable")
                }
                return super.replace(type, before, after)
            }
        }
        val walking = walkingOf(flaky, leases)

        walking.maintain().assert().isFalse()
        walking.pending(type).assert().isFalse()

        leases.olderNode()
        unstamped(log, listOf("d-2"), "hr")
        walking.maintain().assert().isFalse()
        walking.pending(type).assert().isTrue()

        leases.leave("service", "n-0", members)
        failClaim = true
        runCatching { walking.maintain() }.exceptionOrNull()
            .assert().isInstanceOf(StorageUnavailableException::class.java)
        // Still crossed and pending after the failed reclaim.
        walking.pending(type).assert().isTrue()

        failClaim = false
        walking.maintain().assert().isFalse()
        walking.pending(type).assert().isFalse()
        log.accessWalks.walk(type)!!.let {
            it.completed.assert().isTrue()
            it.walked.assert().isEqualTo(2L)
        }
        history(log, "d-2").assert().containsExactly(access("hr"))
    }

    @Test
    fun `each time a node of another schema is seen beside a recorded walk, one warning names the type and the page`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            unstamped(log, listOf("d-1"), "sales")
            val walking = walking(log, leases)
            LoggedEvents.of<AccessWalking>().use { logged ->
                val warnings = { logged.events.filter { it.level == Level.WARN }.map { it.formattedMessage } }
                // The log records the other schema's walk, whose node is up: a rolling deployment under way.
                log.accessWalks.replace(
                    type,
                    null,
                    AccessWalk.first(older, mapOf(0 to 0L), completed = true)
                ).assert().isTrue()
                leases.olderNode()
                walking.maintain().assert().isFalse()
                warnings().assert().isEmpty()

                leases.leave("service", "n-0", members)
                walking.maintain().assert().isFalse()
                repeat(2) { time ->
                    leases.olderNode()
                    repeat(3) { walking.maintain().assert().isFalse() }
                    warnings().assert().hasSize(time + 1).last().asString()
                        .contains("$type", "[$schema]", "https://wow.ahoo.me/operate/replay#access-attributes")
                    leases.leave("service", "n-0", members)
                    walking.maintain().assert().isFalse()
                }
            }
        }

    @Test
    fun `a node of another schema that comes after another node claimed the walk again has it claimed once more`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            unstamped(log, listOf("d-1"), "sales")
            fun node(id: String) = accessWalkingWithMembership(
                "office",
                LeaseGroup.of("service", "office"),
                id,
                listOf(model),
                Kernel(log),
                { log },
                leases,
                options,
                time = walkTime,
            )
            val first = node("n-1")
            val second = node("n-2")
            listOf(first, second).forEach { it.maintain() }
            leases.olderNode()
            unstamped(log, listOf("d-2"), "hr")
            listOf(first, second).forEach { it.maintain() }
            leases.leave("service", "n-0", members)
            // The second claims the walk again, completes it and stops, before the first's next run.
            second.maintain().assert().isFalse()
            second.stopWithMembership()
            log.accessWalks.walk(type)!!.walked.assert().isEqualTo(2L)

            // The first sees the next one with that walk recorded.
            leases.olderNode()
            first.maintain().assert().isFalse()
            unstamped(log, listOf("d-3"), "legal")
            leases.leave("service", "n-0", members)
            first.maintain().assert().isFalse()
            first.pending(type).assert().isFalse()
            log.accessWalks.walk(type)!!.walked.assert().isEqualTo(3L)
            history(log, "d-3").assert().containsExactly(access("legal"))
        }

    @Test
    fun `a second node adopts an in-flight second walk without starting a third`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        val leases = InMemoryLeaseStore()
        val time = TestTimeSource()
        unstamped(log, listOf("d-1"), "sales")
        var expireAfterPage = false
        val stepping = object : WalkLog(log) {
            override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage {
                val page = super.aggregates(type, after, limit)
                if (expireAfterPage) {
                    time += 2.seconds
                }
                return page
            }
        }
        val first = accessWalkingWithMembership(
            "office",
            LeaseGroup.of("service", "office"),
            "n-1",
            listOf(model),
            Kernel(stepping),
            { stepping },
            leases,
            AccessStampOptions(walkBatch = 1, walkRate = 1_000_000, interval = 1.seconds),
            observer = observer,
            time = time,
        )
        val second = accessWalkingWithMembership(
            "office",
            LeaseGroup.of("service", "office"),
            "n-2",
            listOf(model),
            Kernel(log),
            { log },
            leases,
            options,
            observer = observer,
            time = walkTime,
        )

        first.maintain().assert().isFalse()
        second.maintain().assert().isFalse()
        leases.olderNode()
        unstamped(log, listOf("d-2", "d-3"), "hr")
        first.maintain().assert().isFalse()
        second.maintain().assert().isFalse()

        // First claims W2 and stops after 1 page (W2 is in-flight, completed = false).
        leases.leave("service", "n-0", members)
        expireAfterPage = true
        first.maintain().assert().isTrue()
        log.accessWalks.walk(type)!!.completed.assert().isFalse()

        // Second sees no older node left and adopts first's in-flight W2; stays pending and does not re-claim.
        second.maintain().assert().isFalse()
        second.ownWalk(type)!!.completed.assert().isFalse()
        second.pending(type).assert().isTrue()
    }

    @Test
    fun `if another schema replaces the walk before reclaim, the node adopts it and stays pending`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            unstamped(log, listOf("d-1"), "sales")
            val walking = walking(log, leases)

            walking.maintain().assert().isFalse()
            leases.olderNode()
            unstamped(log, listOf("d-2"), "hr")
            walking.maintain().assert().isFalse()
            walking.pending(type).assert().isTrue()

            // Before reclaim runs, a live node of another schema claims the walk in the log.
            leases.leave("service", "n-0", members)
            val newer = "department:text;tier:text"
            leases.heartbeat(
                "service",
                "n-newer",
                "n-newer",
                30.seconds,
                setOf(ModelMembership.groupOf(type, 1, newer)),
                members,
            )
            val current = checkNotNull(log.accessWalks.walk(type))
            log.accessWalks.replace(type, current, current.claimed(newer, mapOf(0 to 2L))).assert().isTrue()

            walking.maintain().assert().isFalse()
            walking.walks()[type]!!.schema.assert().isEqualTo(newer)
            walking.ownWalk(type).assert().isNull()
            walking.pending(type).assert().isTrue()
        }
}
