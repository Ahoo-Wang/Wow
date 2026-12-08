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
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test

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
            val snapshots = AccessSnapshots { ref, _, state ->
                rewritten += ref to Kernel(log).accessOf(raised, state.state)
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
            val leases = InMemoryLeaseStore()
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
            later.maintain()
            log.walk(type)!!.let {
                it.schema.assert().isEqualTo("department:string;revision=2")
                it.completed.assert().isTrue()
            }
            history(log, "d-1").assert().containsExactly(access("LEGAL"), access("LEGAL"))
        }

    @Test
    fun `a rollback to the earlier revision walks the history again once the later revision's last node stopped`(): Unit =
        runBlocking {
            val log = walkedAsWritten()
            val leases = InMemoryLeaseStore()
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
}
