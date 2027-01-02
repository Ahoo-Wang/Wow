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
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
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

    private fun node(
        log: InMemoryEventLog,
        model: AggregateModel<*>,
        node: String = "n-1",
        leases: InMemoryLeaseStore = InMemoryLeaseStore(),
    ) = accessWalkingWithMembership(
        "office",
        LeaseGroup.of("service", "office"),
        node,
        listOf(model),
        Kernel(log),
        { log },
        leases,
        options,
        time = walkTime,
    )

    /** A log whose history the fixtures' model walked: stamped with its departments as written. */
    private fun walkedAsWritten(leases: InMemoryLeaseStore = InMemoryLeaseStore()): InMemoryEventLog = runBlocking {
        val log = InMemoryEventLog()
        unstamped(log, listOf("d-1", "d-2"), "sales", "legal")
        node(log, model, leases = leases).apply {
            maintain()
            stopWithMembership()
        }
        log.accessWalks.walk(type)!!.completed.assert().isTrue()
        history(log, "d-1").assert().containsExactly(access("legal"), access("legal"))
        log
    }

    @Test
    fun `a derivation changed under the same revision claims no walk, and the history keeps the earlier values`(): Unit =
        runBlocking {
            val log = walkedAsWritten()
            val before = log.accessWalks.walk(type)
            node(log, upperCased(revision = 1)).maintain()
            log.accessWalks.walk(type).assert().isEqualTo(before)
            history(log, "d-1").assert().containsExactly(access("legal"), access("legal"))
        }

    @Test
    fun `a raised revision claims the walk again, and the history takes what the state derives now`(): Unit =
        runBlocking {
            val log = walkedAsWritten()
            val raised = upperCased(revision = 2)
            node(log, raised).maintain()
            log.accessWalks.walk(type)!!.let {
                it.schema.assert().isEqualTo("department:string;revision=2")
                it.walked.assert().isEqualTo(2)
                it.completed.assert().isTrue()
            }
            listOf("d-1", "d-2").forEach { id ->
                history(log, id).assert().containsExactly(access("LEGAL"), access("LEGAL"))
            }
        }

    @Test
    fun `two revisions up at once walk nothing, and the walk starts once the earlier revision's last node stopped`(): Unit =
        runBlocking {
            val leases = InMemoryLeaseStore()
            val log = walkedAsWritten(leases)
            val earlier = node(log, model, "n-1", leases)
            val later = node(log, upperCased(revision = 2), "n-2", leases)
            earlier.enterMembership(noHeartbeats)
            later.enterMembership(noHeartbeats)
            repeat(2) {
                later.maintain()
                earlier.maintain()
            }
            log.accessWalks.walk(type)!!.schema.assert().isEqualTo("department:string")
            history(log, "d-1").assert().containsExactly(access("legal"), access("legal"))

            earlier.stopWithMembership()
            later.maintain()
            log.accessWalks.walk(type)!!.let {
                it.schema.assert().isEqualTo("department:string;revision=2")
                it.completed.assert().isTrue()
            }
            history(log, "d-1").assert().containsExactly(access("LEGAL"), access("LEGAL"))
        }

    @Test
    fun `a revision raised once more is walked whole from what the log records, the walk before it completed or not`(): Unit =
        runBlocking {
            for (completed in listOf(true, false)) {
                val leases = InMemoryLeaseStore()
                val log = walkedAsWritten(leases)
                val schema = AccessSchema.of(upperCased(revision = 2))
                val current = checkNotNull(log.accessWalks.walk(type))
                val before = current.claimed(schema, mapOf(0 to 4L), completed = completed)
                log.accessWalks.replace(type, current, before).assert().isTrue()
                val earlier = node(log, upperCased(revision = 2), "n-2", leases)
                earlier.enterMembership(noHeartbeats)

                val raised = node(log, upperCased(revision = 3), "n-3", leases)
                raised.enterMembership(noHeartbeats)
                raised.maintain()
                log.accessWalks.walk(type)!!.schema.assert().isEqualTo(schema)
                raised.pending(type).assert().isTrue()

                earlier.stopWithMembership()
                raised.maintain()
                raised.pending(type).assert().isFalse()
                log.accessWalks.walk(type)!!.let {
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
            val leases = InMemoryLeaseStore()
            val later = node(log, upperCased(revision = 2), "n-2", leases)
            later.enterMembership(noHeartbeats)
            later.maintain()
            history(log, "d-1").assert().containsExactly(access("LEGAL"), access("LEGAL"))

            val rolledBack = node(log, model, "n-3", leases)
            rolledBack.enterMembership(noHeartbeats)
            rolledBack.maintain()
            log.accessWalks.walk(type)!!.schema.assert().isEqualTo("department:string;revision=2")
            history(log, "d-1").assert().containsExactly(access("LEGAL"), access("LEGAL"))

            later.stopWithMembership()
            rolledBack.maintain()
            log.accessWalks.walk(type)!!.let {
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

                override suspend fun stamp(stamp: AccessStamp) = error("Batched via stampAll.")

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
            log.accessWalks.walk(type)!!.let {
                it.completed.assert().isFalse()
                it.walked.assert().isEqualTo(0)
            }
            stamped.assert().isEmpty()

            // Once the sink recovers, the next run pushes all re-stamped records and completes the walk.
            failSink = false
            walking.maintain()
            log.accessWalks.walk(type)!!.let {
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
