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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A version that derives an access attribute another way, its name, kind and multiplicity unchanged, has the access
 * schema of the version before: its history keeps the earlier values, until the model raises its access revision,
 * which claims the walk again (#7379).
 */
class AccessRevisionWalkTest : AccessWalkingFixtures() {
    /** The document of the fixtures, its department derived in upper case, at [revision]. */
    private fun upperCased(revision: Int) = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
        access(department) { it.department?.uppercase() }
        accessRevision(revision)
    }

    /** The clock of a lease store whose memberships expire as the test moves it. */
    private val clock = TestClock()

    private fun node(
        log: InMemoryEventLog,
        model: AggregateModel<*>,
        node: String = "n-1",
        leases: InMemoryLeaseStore = InMemoryLeaseStore(),
        snapshots: AccessSnapshots = AccessSnapshots.NONE,
    ) = AccessWalking(
        "office",
        LeaseGroup.of("service", "office"),
        node,
        listOf(model),
        Kernel(log),
        { log },
        leases,
        options,
        snapshots = snapshots,
        time = walkTime,
    )

    /** A log whose history the fixtures' model walked: stamped with its departments as written. */
    private fun walkedAsWritten(leases: InMemoryLeaseStore = InMemoryLeaseStore()): InMemoryEventLog = runBlocking {
        val log = InMemoryEventLog()
        unstamped(log, listOf("d-1", "d-2"), "sales", "legal")
        node(log, model, leases = leases).maintain()
        log.walk(type)!!.completed.assert().isTrue()
        history(log, "d-1").assert().containsExactly(access("legal"), access("legal"))
        log
    }

    @Test
    fun `a derivation changed under the same revision claims no walk, and the history keeps the earlier values`(): Unit =
        runBlocking {
            val log = walkedAsWritten()
            val before = log.walk(type)
            node(log, upperCased(revision = 1)).maintain()
            log.walk(type).assert().isEqualTo(before)
            history(log, "d-1").assert().containsExactly(access("legal"), access("legal"))
        }

    @Test
    fun `a raised revision claims the walk again, and the history and snapshots take what the state derives now`(): Unit =
        runBlocking {
            val log = walkedAsWritten()
            val raised = upperCased(revision = 2)
            val rewritten = ArrayList<Pair<AggregateRef, Map<String, Any?>>>()
            val snapshots = AccessSnapshots { ref, history ->
                rewritten += ref to Kernel(log).accessOf(raised, history.state.state)
            }
            node(log, raised, snapshots = snapshots).maintain()
            log.walk(type)!!.let {
                it.schema.assert().isEqualTo("department:string;revision=2")
                it.walked.assert().isEqualTo(2)
                it.completed.assert().isTrue()
            }
            listOf("d-1", "d-2").forEach { id ->
                history(log, id).assert().containsExactly(access("LEGAL"), access("LEGAL"))
            }
            rewritten.assert().containsExactlyInAnyOrder(
                type.ref("tenant", "d-1") to mapOf("department" to "LEGAL"),
                type.ref("tenant", "d-2") to mapOf("department" to "LEGAL"),
            )
        }

    @Test
    fun `two revisions up at once walk nothing, and the walk starts once the earlier revision's last node stopped`(): Unit =
        runBlocking {
            val leases = InMemoryLeaseStore(clock)
            val log = walkedAsWritten(leases)
            val earlier = node(log, model, "n-1", leases)
            val later = node(log, upperCased(revision = 2), "n-2", leases)
            earlier.enter(noHeartbeats)
            later.enter(noHeartbeats)
            repeat(2) {
                later.maintain()
                earlier.maintain()
            }
            log.walk(type)!!.schema.assert().isEqualTo("department:string")
            history(log, "d-1").assert().containsExactly(access("legal"), access("legal"))

            earlier.stop()
            clock.advance(options.memberTtl)
            later.maintain()
            log.walk(type)!!.let {
                it.schema.assert().isEqualTo("department:string;revision=2")
                it.completed.assert().isTrue()
            }
            history(log, "d-1").assert().containsExactly(access("LEGAL"), access("LEGAL"))
        }

    @Test
    fun `a revision raised once more is walked whole from what the log records, the walk before it completed or not`(): Unit =
        runBlocking {
            for (completed in listOf(true, false)) {
                val leases = InMemoryLeaseStore(clock)
                val log = walkedAsWritten(leases)
                val schema = AccessSchema.of(upperCased(revision = 2))
                val before = AccessWalk(schema, mapOf(0 to 4L), completed = completed)
                log.claim(type, before, expected = AccessSchema.of(model)).assert().isTrue()
                val earlier = node(log, upperCased(revision = 2), "n-2", leases)
                earlier.enter(noHeartbeats)

                val raised = node(log, upperCased(revision = 3), "n-3", leases)
                raised.enter(noHeartbeats)
                raised.maintain()
                log.walk(type).assert().isEqualTo(before)
                raised.pending(type).assert().isTrue()

                earlier.stop()
                clock.advance(options.memberTtl)
                raised.maintain()
                raised.pending(type).assert().isFalse()
                log.walk(type)!!.let {
                    it.schema.assert().isEqualTo("department:string;revision=3")
                    it.walked.assert().isEqualTo(2)
                    it.completed.assert().isTrue()
                }
                listOf("d-1", "d-2").forEach { id ->
                    history(log, id).assert().containsExactly(access("LEGAL"), access("LEGAL"))
                }
            }
        }

    @Test
    fun `a rollback to the earlier revision walks the history again once the later revision's last node stopped`(): Unit =
        runBlocking {
            val log = walkedAsWritten()
            val leases = InMemoryLeaseStore(clock)
            val later = node(log, upperCased(revision = 2), "n-2", leases)
            later.enter(noHeartbeats)
            later.maintain()
            history(log, "d-1").assert().containsExactly(access("LEGAL"), access("LEGAL"))

            val rolledBack = node(log, model, "n-3", leases)
            rolledBack.enter(noHeartbeats)
            rolledBack.maintain()
            log.walk(type)!!.schema.assert().isEqualTo("department:string;revision=2")
            history(log, "d-1").assert().containsExactly(access("LEGAL"), access("LEGAL"))

            later.stop()
            clock.advance(options.memberTtl)
            rolledBack.maintain()
            log.walk(type)!!.let {
                it.schema.assert().isEqualTo("department:string")
                it.completed.assert().isTrue()
            }
            history(log, "d-1").assert().containsExactly(access("legal"), access("legal"))
        }

    @Test
    fun `an access schema names a raised revision after the attributes, and revision 1 not at all`() {
        AccessSchema.of(upperCased(revision = 1)).assert().isEqualTo("department:string")
        AccessSchema.of(upperCased(revision = 3)).assert().isEqualTo("department:string;revision=3")
        AccessSchema.of(
            aggregate<Document>("office", "bare") {
                initial { Document(it.id) }
                accessRevision(2)
            }
        ).assert().isEqualTo("revision=2")
        AccessSchema.hashOf(AccessSchema.of(upperCased(revision = 2)))
            .assert().isNotEqualTo(AccessSchema.hashOf(AccessSchema.of(upperCased(revision = 1))))
    }

    @Test
    fun `a raised revision pushes re-stamped records to a state-only sink target and fails closed on sink unavailability`(): Unit =
        runBlocking {
            val log = walkedAsWritten()
            val raised = upperCased(revision = 2)
            val stamped = ArrayList<AccessStamp>()
            var failSink = true
            val stateSink = object : AccessStamps {
                override val stampsHistory: Boolean get() = false

                override suspend fun stamp(ref: AggregateRef, access: Map<String, Any?>, asOf: Int, from: Int, until: Int) =
                    error("Batched via stampAll.")

                override suspend fun stampAll(stamps: List<AccessStamp>): Int {
                    if (failSink) {
                        throw StorageUnavailableException("warehouse unavailable")
                    }
                    stamped += stamps
                    return stamps.size
                }
            }
            val walking = node(log, raised).also {
                it.target(type, stateSink)
            }
            // A state-only target does not mark the type as having an external history-stamping events store.
            walking.targeted(type).assert().isFalse()

            // Sink failure must fail closed: walk does not complete or advance its cursor.
            assertThrows<StorageUnavailableException> { walking.maintain() }
            log.walk(type)!!.let {
                it.completed.assert().isFalse()
                it.walked.assert().isEqualTo(0)
            }
            stamped.assert().isEmpty()

            // Once the sink recovers, the next run pushes all re-stamped records and completes the walk.
            failSink = false
            walking.maintain()
            log.walk(type)!!.let {
                it.schema.assert().isEqualTo("department:string;revision=2")
                it.walked.assert().isEqualTo(2)
                it.completed.assert().isTrue()
            }
            stamped.map { it.ref.id to it.access["department"] }.assert().containsExactlyInAnyOrder(
                "d-1" to "LEGAL",
                "d-2" to "LEGAL",
            )
        }
}
