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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Any walk of this node's schema (completed with `walked > 0` or in-flight) that sees a cluster member serving the
 * type under another schema stays pending from the crossing until a second walk completes once no member of another
 * schema remains (#7462).
 */
class AccessWalkCrossingTest : AccessWalkingFixtures() {
    private val schema = AccessSchema.of(model)
    private val members = "office#access"
    private val older = "department:integer"

    private suspend fun InMemoryLeaseStore.olderNode() =
        heartbeat("service", "n-0", "n-0", 30.seconds, setOf("document@${AccessSchema.hashOf(older)}"), members)

    private fun stampedCount() = observed.filterIsInstance<ObservedEvent.AccessStamped>().size

    @Test
    fun `a completed walk with walked aggregates marks pending on crossing and runs a second walk once the older node leaves`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            unstamped(log, listOf("d-1", "d-2"), "sales", "legal")
            val walking = walking(log, leases)

            walking.maintain().assert().isFalse()
            log.walk(type)!!.let {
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
            log.walk(type)!!.walked.assert().isEqualTo(2L)

            // Once the older node leaves, the next run re-claims over the new heads and walks all 3 aggregates.
            leases.leave("service", "n-0", members)
            walking.maintain().assert().isFalse()
            walking.pending(type).assert().isFalse()
            log.walk(type)!!.let {
                it.schema.assert().isEqualTo(schema)
                it.completed.assert().isTrue()
                it.walked.assert().isEqualTo(3L)
            }
            history(log, "d-3").assert().containsExactly(access("hr"))
        }

    @Test
    fun `an in-flight walk crossed before completion stays pending after finishing and triggers a second walk`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            val time = TestTimeSource()
            unstamped(log, listOf("d-1", "d-2"), "sales")
            var expireAfterPage = true
            val stepping = object : EventLog by log, AccessWalks by log {
                override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage {
                    val page = log.aggregates(type, after, limit)
                    if (expireAfterPage) {
                        time += 2.seconds
                    }
                    return page
                }
            }
            val walking = AccessWalking(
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

            // First run claims W1 and walks 1 of 2 aggregates before its deadline passes.
            walking.maintain().assert().isTrue()
            log.walk(type)!!.completed.assert().isFalse()
            walking.pending(type).assert().isTrue()

            // While W1 is in-flight, an older node joins, appends d-3 past W1's heads, is observed, and leaves.
            leases.olderNode()
            unstamped(log, listOf("d-3"), "hr")
            walking.maintain().assert().isTrue()
            leases.leave("service", "n-0", members)

            // W1 finishes its final page; pending() must STAY true (zero blink to false) because W1 was crossed.
            expireAfterPage = false
            walking.maintain().assert().isFalse()
            log.walk(type)!!.completed.assert().isTrue()
            walking.pending(type).assert().isTrue()

            // Next run sees W1 completed with no older node left, re-claims W2 over new heads, and stamps d-3.
            walking.maintain().assert().isFalse()
            walking.pending(type).assert().isFalse()
            log.walk(type)!!.let {
                it.completed.assert().isTrue()
                it.walked.assert().isEqualTo(3L)
            }
            history(log, "d-3").assert().containsExactly(access("hr"))
        }

    @Test
    fun `of two nodes that saw a crossing after a completed walk, the second adopts the first's new walk`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            unstamped(log, listOf("d-1", "d-2"), "sales")
            val first = walking(log, leases)
            val second = AccessWalking(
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
            log.walk(type)!!.walked.assert().isEqualTo(3L)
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
        val flaky = object : EventLog by log, AccessWalks by log {
            override suspend fun claim(type: AggregateType, walk: AccessWalk, expected: String?): Boolean {
                if (failClaim) {
                    throw StorageUnavailableException("temporarily unavailable")
                }
                return log.claim(type, walk, expected)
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
        log.walk(type)!!.let {
            it.completed.assert().isTrue()
            it.walked.assert().isEqualTo(2L)
        }
        history(log, "d-2").assert().containsExactly(access("hr"))
    }

    @Test
    fun `a second node adopts an in-flight second walk without starting a third`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        val leases = InMemoryLeaseStore()
        val time = TestTimeSource()
        unstamped(log, listOf("d-1"), "sales")
        var expireAfterPage = false
        val stepping = object : EventLog by log, AccessWalks by log {
            override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage {
                val page = log.aggregates(type, after, limit)
                if (expireAfterPage) {
                    time += 2.seconds
                }
                return page
            }
        }
        val first = AccessWalking(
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
        val second = AccessWalking(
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
        log.walk(type)!!.completed.assert().isFalse()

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

            // Before reclaim runs, another schema claims the walk in the log.
            leases.leave("service", "n-0", members)
            val newer = "department:text;tier:text"
            log.claim(type, AccessWalk(newer, mapOf(0 to 2L)), expected = schema).assert().isTrue()

            walking.maintain().assert().isFalse()
            walking.walks()[type]!!.schema.assert().isEqualTo(newer)
            walking.ownWalk(type).assert().isNull()
            walking.pending(type).assert().isTrue()
        }
}
