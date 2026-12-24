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
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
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
    fun `an in-flight walk that was crossed is claimed again once the older node left, and nodes that start then finish it`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            val time = TestTimeSource()
            unstamped(log, listOf("d-1", "d-2", "d-3"), "sales")
            // A run walks a page of one aggregate, then its deadline passed.
            val stepping = object : EventLog by log, AccessWalks by log {
                override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
                    log.aggregates(type, after, limit).also { time += 2.seconds }
            }
            fun node(id: String) = AccessWalking(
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
            val crossed = log.walk(type)!!

            // While the walk is under way, an older node joins, appends an aggregate it has passed, is seen, and leaves.
            leases.olderNode()
            unstamped(log, listOf("d-0"), "hr")
            staying.maintain().assert().isTrue()
            leases.leave("service", "n-0", members)
            log.walk(type)!!.let {
                it.heads.assert().isEqualTo(crossed.heads)
                it.completed.assert().isFalse()
            }

            // The next run claims it again, over the heads by now, with an aggregate of the first left to walk.
            staying.maintain().assert().isTrue()
            log.walk(type)!!.let {
                it.schema.assert().isEqualTo(schema)
                it.heads.assert().isNotEqualTo(crossed.heads)
                it.walked.assert().isEqualTo(1L)
                it.completed.assert().isFalse()
            }
            staying.pending(type).assert().isTrue()

            // The node that saw the older one is replaced: its successor finishes the walk the log records.
            staying.stop()
            val successor = node("n-2")
            repeat(4) { successor.maintain() }
            successor.pending(type).assert().isFalse()
            log.walk(type)!!.let {
                it.completed.assert().isTrue()
                it.walked.assert().isEqualTo(4L)
            }
            history(log, "d-0").assert().containsExactly(access("hr"))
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

            repeat(2) {
                first.maintain().assert().isFalse()
                second.maintain().assert().isFalse()
                walkTime += options.memberTtl
            }
            first.unsettled(type).assert().isFalse()
            second.unsettled(type).assert().isFalse()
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
    fun `a log store that is down holds back the claims of its own types alone, whatever their order`(): Unit =
        runBlocking {
            val letter = aggregate<Document>("office", "letter") {
                initial { Document(it.id) }
                decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
                evolve<Moved> { department = it.department }
                access(department) { it.department }
            }
            for (models in listOf(listOf(model, letter), listOf(letter, model))) {
                val order = models.joinToString { it.type.name }
                val leases = InMemoryLeaseStore()
                val documents = InMemoryEventLog()
                val letters = InMemoryEventLog()
                var down = false
                val lettersStore = object : EventLog by letters, AccessWalks by letters {
                    override suspend fun walk(type: AggregateType): AccessWalk? {
                        if (down) throw StorageUnavailableException("The letters' store is down.")
                        return letters.walk(type)
                    }
                }
                val logOf = { of: AggregateType -> if (of == type) documents else lettersStore }
                fun node(id: String) = AccessWalking(
                    "office",
                    LeaseGroup.of("service", "office"),
                    id,
                    models,
                    Kernel(documents),
                    logOf,
                    leases,
                    options,
                    time = walkTime,
                )
                unstamped(documents, listOf("d-1"), "sales")
                val ref = letter.type.ref("tenant", "l-1")
                Kernel(letters).execute(letter, Command("c-1", "r-1", ref, Move("sales"), scope = Scope("alice")))
                val staying = node("n-1")
                staying.maintain().assert().isFalse()
                staying.pending(type).assert().isFalse()
                val lettersWalk = letters.walk(letter.type)

                // A node of another schema of both types comes and goes while the letters' store is down.
                down = true
                val served = models.map { "${it.type.name}@${AccessSchema.hashOf(older)}" }.toSet()
                leases.heartbeat("service", "n-0", "n-0", 30.seconds, served, members)
                unstamped(documents, listOf("d-2"), "hr")
                val run = suspend { runCatching { staying.maintain() }.exceptionOrNull() }
                run().assert().describedAs(order).isInstanceOf(StorageUnavailableException::class.java)
                leases.leave("service", "n-0", members)
                run().assert().describedAs(order).isInstanceOf(StorageUnavailableException::class.java)
                // A walk that could not be read is not claimed again on what the node knew of it.
                letters.walk(letter.type).assert().isEqualTo(lettersWalk)

                // The log records the documents' walk that is left: a node that starts then runs it.
                staying.stop()
                down = false
                val successor = node("n-2")
                repeat(2) { successor.maintain() }
                successor.pending(type).assert().describedAs(order).isFalse()
                history(documents, "d-2").assert().describedAs(order).containsExactly(access("hr"))
            }
        }

    @Test
    fun `a node of another schema that comes after another node claimed the walk again has it claimed once more`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            unstamped(log, listOf("d-1"), "sales")
            fun node(id: String) = AccessWalking(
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
            second.stop()
            log.walk(type)!!.walked.assert().isEqualTo(2L)

            // The first sees the next one with that walk recorded.
            leases.olderNode()
            first.maintain().assert().isFalse()
            unstamped(log, listOf("d-3"), "legal")
            leases.leave("service", "n-0", members)
            first.maintain().assert().isFalse()
            first.pending(type).assert().isFalse()
            log.walk(type)!!.walked.assert().isEqualTo(3L)
            history(log, "d-3").assert().containsExactly(access("legal"))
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
