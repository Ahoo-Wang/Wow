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
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.health.failingLoopNames
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * A walk's runs: taken over once a dead node's lease expires, a failing run logged and the next one run, a run past its
 * deadline left for the next, a claim lost or moved, and a walk another node leads left to it.
 */
class AccessWalkRunsTest : AccessWalkingFixtures() {
    /** [log], whose claims, or advances, another node's claim of the schema `other` precedes. */
    private class Contended(
        log: InMemoryEventLog,
        val claims: Boolean = false,
        val advances: Boolean = false,
    ) : WalkLog(log) {
        override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean {
            if (claims && before == null) {
                super.replace(type, null, AccessWalk.first("other", after.heads))
            }
            if (advances && isAdvance(before, after)) {
                super.replace(type, before, before!!.claimed("other", emptyMap()))
            }
            return super.replace(type, before, after)
        }

        private fun isAdvance(before: AccessWalk?, after: AccessWalk): Boolean =
            before != null && after.epoch == before.epoch && after.crossings == before.crossings
    }

    @Test
    fun `a walk whose node died is taken over once its lease expires, from the cursor it recorded`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        val ids = (1..6).map { "d-$it" }
        unstamped(log, ids, "sales", "legal")
        val clock = TestClock()
        val leases = InMemoryLeaseStore(clock)
        val inWalkOrder = log.accessWalks.aggregates(type, null, ids.size).refs.map { it.id }
        // A slow walk that its run's deadline leaves part way, its lease held: what a node's death leaves behind. Each
        // page it reads takes 100 ms of its clock, so the deadline 250 ms on passes after its third page (#8489).
        val time = TestTimeSource()
        val slow = object : WalkLog(log) {
            override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
                super.aggregates(type, after, limit).also { time += 100.milliseconds }
        }
        val dying = AccessWalking(
            "office",
            LeaseGroup.of("service", "office"),
            "n-1",
            listOf(model),
            Kernel(slow),
            { slow },
            leases,
            AccessStampOptions(walkBatch = 1, walkRate = 10, interval = 250.milliseconds),
            time = time,
        )
        dying.maintain().assert().isTrue()
        val left = log.accessWalks.walk(type)!!
        left.completed.assert().isFalse()
        left.cursor.assert().isNotNull()
        val recorded = left.walked.toInt()
        recorded.assert().isBetween(1, ids.size - 1)

        val taking = Recording(log)
        val next = AccessWalking(
            "office",
            LeaseGroup.of("service", "office"),
            "n-2",
            listOf(model),
            Kernel(taking),
            { taking },
            leases,
            options,
            time = walkTime,
        )
        // While the dead node's lease lives, the walk stays its own.
        next.maintain().assert().isFalse()
        taking.calls.assert().isEmpty()
        log.accessWalks.walk(type).assert().isEqualTo(left)

        clock.advance(options.leaseTtl + 1.milliseconds)
        withTimeout(10.seconds) {
            while (next.maintain()) continue
        }
        // From the recorded cursor: what the dead node recorded is not read again, the rest once each.
        taking.calls.filter { it.startsWith("read") }.assert()
            .containsExactlyElementsOf(inWalkOrder.drop(recorded).map { "read $it" })
        ids.forEach { history(log, it).assert().containsExactly(access("legal"), access("legal")) }
        log.accessWalks.walk(type)!!.let {
            it.completed.assert().isTrue()
            it.walked.assert().isEqualTo(ids.size.toLong())
            it.schema.assert().isEqualTo(left.schema)
            it.heads.assert().isEqualTo(left.heads)
        }
        next.walks().getValue(type).completed.assert().isTrue()
    }

    @Test
    fun `a run that fails is logged and the next one runs, and stopping leaves the membership`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        unstamped(log, listOf("d-1"), "sales")
        val leases = InMemoryLeaseStore()
        var broken = false
        val logger = LoggerFactory.getLogger(AccessWalking::class.java) as Logger
        val warnings = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(warnings)
        val walking = AccessWalking(
            "office",
            LeaseGroup.of("service", "office"),
            "n-1",
            listOf(model),
            Kernel(log),
            { if (broken) error("The log is down.") else log },
            leases,
            AccessStampOptions(walkRate = 1_000_000, interval = 50.milliseconds),
            observer = observer,
        )
        broken = true
        val scope = CoroutineScope(Dispatchers.Default)
        walking.enter(scope)
        walking.start(scope)
        // Two runs failed, each logged once it ended: the second ran after the first.
        eventually { synchronized(warnings) { warnings.list.count { "they run again" in it.formattedMessage } } >= 2 }
        logger.detachAppender(warnings)
        log.accessWalks.walk(type).assert().isNull()
        broken = false
        eventually(5.seconds) { log.accessWalks.walk(type)?.completed == true }
        leases.members("service", "office#model").map { it.node }.assert().containsExactly("n-1")
        walking.stop()
        leases.members("service", "office#model").assert().isEmpty()
        scope.cancel()
        walking.toString().assert().isEqualTo("AccessWalking(office)")
    }

    @Test
    fun `a run the store refuses is an error naming it, once a run, and one the store was down for is none`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            unstamped(log, listOf("d-1"), "sales")
            val refusal = "This store's account may not update the registry wow_log_aggregate, where the access " +
                "walks of [office.document] record their claim and their progress."
            var failure: Exception = IllegalStateException(refusal)
            val claims = AtomicInteger()
            val refusing = object : WalkLog(log) {
                override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean {
                    claims.incrementAndGet()
                    throw failure
                }
            }
            val logger = LoggerFactory.getLogger(AccessWalking::class.java) as Logger
            val logged = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(logged)
            val walking = AccessWalking(
                "office",
                LeaseGroup.of("service", "office"),
                "n-1",
                listOf(model),
                Kernel(log),
                { refusing },
                InMemoryLeaseStore(),
                AccessStampOptions(walkRate = 1_000_000, interval = 50.milliseconds),
                observer = observer,
            )
            val scope = CoroutineScope(Dispatchers.Default)
            walking.start(scope)
            fun events(level: Level) = synchronized(logged) { logged.list.filter { it.level == level }.toList() }
            eventually { events(Level.ERROR).size >= 2 }
            failure = StorageUnavailableException("MongoDB is unavailable; retry later.")
            // The claim under way by now may be refused still; the one after it is the outage's.
            val down = claims.get() + 2
            eventually { claims.get() >= down }
            val refused = events(Level.ERROR).size
            eventually { claims.get() >= down + 2 }
            scope.cancel()
            logger.detachAppender(logged)
            val errors = events(Level.ERROR)
            errors.forEach { it.formattedMessage.assert().endsWith("they run again: $refusal") }
            // One line a run, each run claiming once; an outage is the loop's report's to tell.
            errors.size.assert().isEqualTo(refused).isLessThanOrEqualTo(claims.get())
            events(Level.WARN).assert().isEmpty()
        }

    @Test
    fun `runs the store keeps failing should be named in the node's loops, until one works`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        unstamped(log, listOf("d-1"), "sales")
        val down = AtomicBoolean(true)
        val failing = object : WalkLog(log) {
            override suspend fun walk(type: AggregateType): AccessWalk? {
                if (down.get()) throw StorageUnavailableException("The walks cannot be read.")
                return super.walk(type)
            }
        }
        val walking = walkingOf(failing, options = AccessStampOptions(walkRate = 1_000_000, interval = 10.milliseconds))
        val fatals = NodeFatals("node-1")
        val scope = CoroutineScope(Dispatchers.Default + fatals.contextOf(Component.NODE, "background"))
        try {
            walking.start(scope)
            eventually { fatals.failingLoopNames() == listOf("node/background/access walks of office") }

            down.set(false)
            eventually { fatals.failingLoops.isEmpty() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a walk past its run's deadline is left for the next run, which goes on from its cursor`() = runTest {
        val log = InMemoryEventLog()
        unstamped(log, listOf("d-1", "d-2", "d-3"), "sales")
        // On the test's virtual time: the pace's 100 ms pause after each aggregate passes the 50 ms deadline.
        val walking = walkingOf(
            log,
            options = AccessStampOptions(walkBatch = 1, walkRate = 10, interval = 50.milliseconds),
            time = testScheduler.timeSource,
        )
        walking.maintain().assert().isTrue()
        log.accessWalks.walk(type)!!.walked.assert().isLessThan(3)
        var runs = 1
        while (walking.maintain()) runs++
        runs.assert().isGreaterThan(1)
        log.accessWalks.walk(type)!!.let {
            it.completed.assert().isTrue()
            it.walked.assert().isEqualTo(3)
        }
        listOf("d-1", "d-2", "d-3").forEach { history(log, it).assert().containsExactly(access("sales")) }
    }

    @Test
    fun `a claim lost to another node takes its walk, and a walk whose claim moved meanwhile stops`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            unstamped(log, listOf("d-1", "d-2", "d-3"), "sales")
            val lost = walkingOf(Contended(log, claims = true))
            lost.maintain().assert().isFalse()
            lost.walks().getValue(type).schema.assert().isEqualTo("other")
            // No node serves `other`: this node's schema is claimed in its place, and moves again after a page.
            val moved = walkingOf(Contended(log, advances = true))
            moved.maintain().assert().isFalse()
            log.accessWalks.walk(type)!!.schema.assert().isEqualTo("other")
            moved.walks().getValue(type).schema.assert().isEqualTo("other")
        }

    @Test
    fun `a walk another node leads is left to it`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        unstamped(log, listOf("d-1"), "sales")
        val leases = InMemoryLeaseStore()
        leases.acquire(LeaseGroup.of("service", "office#access-walk/document"), 0, "n-0", 30.seconds)
        val walking = walkingOf(log, leases)
        walking.ownWalk(type).assert().isNull()
        walking.maintain().assert().isFalse()
        log.accessWalks.walk(type)!!.walked.assert().isEqualTo(0)
        // Claimed for this node's schema, not completed: pending.
        walking.ownWalk(type)!!.completed.assert().isFalse()
        walking.pending(type).assert().isTrue()
        history(log, "d-1").assert().containsExactly(null)
    }
}
