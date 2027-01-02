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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.observation.ObservedEvent.AccessStamped.Cause
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * During a rolling upgrade where a newer release adds an event field that affects a derived access attribute, an older
 * node that evolves that event with left-out fields (`!whole`) must not stamp its partial-state access attributes over
 * the aggregate's history via either command commit + `wow.access` or `AccessWalking.stampCurrent`; nor may it let
 * `wow.access` checkpoint past a history it did not stamp, which would keep what a revocation took away.
 */
class PartialStateAccessStampingTest {
    class Document(val id: String) {
        var department: String? = null
        var notes: Int = 0
    }

    data class MoveNew(val department: String, val effectiveDepartment: String? = null)
    data class MovedNew(val department: String, val effectiveDepartment: String? = null)
    data class MovedOld(val department: String)
    data class Touch(val note: String)
    data class Touched(val note: String)
    data class Revoke(val by: String)
    data class Revoked(val by: String)

    private val department = AccessAttribute.single<Document, String>("department", String::class.java)

    private val newer = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<MoveNew>(Creation.ALLOWED) { _, cmd ->
            Decision.events(MovedNew(cmd.department, cmd.effectiveDepartment))
        }
        decide<Touch>(Creation.ALLOWED) { _, cmd -> Decision.events(Touched(cmd.note)) }
        evolve<MovedNew>("office.document.Moved") { department = it.effectiveDepartment ?: it.department }
        evolve<Touched>("office.document.Touched") { notes++ }
        evolve<Revoked>("office.document.Revoked") { department = null }
        access(department) { it.department }
    }

    private val older = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Touch>(Creation.ALLOWED) { _, cmd -> Decision.events(Touched(cmd.note)) }
        decide<Revoke>(Creation.ALLOWED) { _, cmd -> Decision.events(Revoked(cmd.by)) }
        evolve<MovedOld>("office.document.Moved") { department = it.department }
        evolve<Touched>("office.document.Touched") { notes++ }
        evolve<Revoked>("office.document.Revoked") { department = null }
        access(department) { it.department }
    }

    @Test
    fun `older node committing or catching up on a state with left-out event fields does not overwrite history access`():
        Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val ref = newer.type.ref("t", "d-1")

        // 1. Newer node commits Moved("A", effectiveDepartment = "B"): stream 1 has department = "B".
        Kernel(log, EventCodec()).execute(
            newer,
            Command("c-1", "r-1", ref, MoveNew("A", effectiveDepartment = "B"), scope = Scope("alice")),
        )
        val expectedB = AccessValues.ofStream(mapOf("department" to "B"), Scope("alice"))
        log.read(ref).toList().single().access.assert().isEqualTo(expectedB)

        // 2. Older node (which drops `effectiveDepartment`) loads partial state and commits Touch.
        val olderKernel = Kernel(log, EventCodec())
        olderKernel.execute(older, Command("c-2", "r-2", ref, Touch("ping"), scope = Scope("alice")))

        // 3. AccessStamping and AccessWalking on the older node process stream 2.
        val olderWalking = accessWalkingWithMembership(
            "office",
            LeaseGroup.of("svc", "office"),
            "old-node",
            listOf(older),
            olderKernel,
            { log },
            InMemoryLeaseStore(),
        )
        val olderStamping = AccessStamping(
            "office",
            listOf(older),
            olderKernel,
            { log.accessWalks },
            walking = olderWalking,
        ).subscription
        log.readEntries(ref).toList().forEach { entry ->
            olderStamping.handle(olderStamping.decoder.decode(entry.stream, entry.position, null))
        }
        // It says that it did not stamp the history, and so does a retry's stamp of what a parking held back.
        listOf<suspend () -> Unit>(
            { olderWalking.stampCurrent(older, ref, Cause.CATCH_UP) },
            { olderWalking.stampRetried(ref) },
        ).forEach { stamp ->
            val partial = assertThrows<PartialStateAccessException> { runBlocking { stamp() } }
            partial.ref.assert().isEqualTo(ref)
            partial.leftOut.single().assert().endsWith("effectiveDepartment")
        }

        // Stream 1 must NOT have been overwritten with partial-state attribute "A".
        log.read(ref).toList().first().access.assert().isEqualTo(expectedB)
    }

    /** `wow.access` of a node of [model], over the stores the nodes share, for the partition they take in turn. */
    private inner class Follower(private val model: AggregateModel<Document>) {
        private val kernel = Kernel(log, EventCodec())
        private val walking = accessWalkingWithMembership(
            "office",
            LeaseGroup.of("svc", "office"),
            "node",
            listOf(model),
            kernel,
            { log },
            InMemoryLeaseStore(),
        )
        val runtime = SubscriptionRuntime(
            testGroup("office"),
            log,
            checkpoints,
            ledger,
            listOf(
                AccessStamping("office", listOf(model), kernel, { log.accessWalks }, walking = walking).subscription,
            ),
            testOptions(maxAttempts = 2),
        )

        /** Runs the partition for [block], then hands it off. */
        suspend fun owns(block: suspend Follower.() -> Unit) {
            runtime.start(setOf(0))
            try {
                block()
            } finally {
                runtime.stop()
            }
        }

        /** How a retry of [ref]'s parking ends here, once the partition is taken up. */
        suspend fun retried(ref: AggregateRef): RetryOutcome {
            var outcome = RetryOutcome.NOT_HERE
            eventually { runtime.retry(AccessStamping.NAME, ref).also { outcome = it } != RetryOutcome.NOT_HERE }
            return outcome
        }
    }

    private val log = InMemoryEventLog(partitions = 1)
    private val checkpoints = InMemoryCheckpointStore()
    private val ledger = InMemoryFailureLedger()

    @Test
    fun `a revocation an older node commits is parked by wow access there, and stamped by a newer node with no further commit`():
        Unit = runBlocking {
        val ref = newer.type.ref("t", "d-1")
        val parked = SubscriptionId("office", AccessStamping.NAME)
        suspend fun departments() = log.read(ref).toList().map { it.access?.get("department") }

        // The newer release's event, which the older one knows without a field, and the completed walk over it.
        Kernel(log, EventCodec()).execute(
            newer,
            Command("c-1", "r-1", ref, MoveNew("A", effectiveDepartment = "B"), scope = Scope("alice")),
        )
        log.accessWalks.replace(
            newer.type,
            null,
            AccessWalk.first(AccessSchema.of(newer), mapOf(0 to log.head(0)!!), completed = true),
        ).assert().isTrue()
        // Both releases know the revocation, but the older one cannot derive what it leaves, so its stream is bare.
        Kernel(log, EventCodec())
            .execute(older, Command("c-2", "r-2", ref, Revoke("audit"), scope = Scope("alice")))
        departments().assert().containsExactly("B", null)

        Follower(older).owns {
            eventually { ledger.parked(parked, ref) != null }
            ledger.parked(parked, ref)!!.reason.assert().contains("PartialStateAccessException")
                .doesNotContain("effectiveDepartment")
            // Its own retry does not resolve it: the history still tells what was revoked.
            retried(ref).assert().isEqualTo(RetryOutcome.PARKED)
        }
        ledger.parked(parked, ref).assert().isNotNull()
        departments().assert().containsExactly("B", null)

        Follower(newer).owns { retried(ref).assert().isEqualTo(RetryOutcome.RESOLVED) }
        ledger.parked(parked, ref).assert().isNull()
        val revoked = AccessValues.ofStream(mapOf("department" to null), Scope("alice"))
        log.read(ref).toList().map { it.access }.assert().containsExactly(revoked, revoked)
    }
}
