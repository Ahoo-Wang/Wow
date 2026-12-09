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
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.observation.ObservedEvent.AccessStamped.Cause
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * A walk's re-stamp of a stream at its own version invalidates [AccessStamping]'s memory of the aggregate's last
 * attributes, both on the node that walked and on another node whose follower owns `wow.access` (#7800).
 */
class AccessWalkStampingInvalidationTest : AccessWalkingFixtures() {
    /**
     * Revision 2 raises `accessRevision = 2` and maps `"sales"` to `"eng"` while mapping `"rev2-sales"` to `"sales"`:
     * keys are unchanged, so a stale `(h, sales)` remembered before the walk coincides with commit `h+1`.
     */
    private val rev2 = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
        accessRevision(2)
        access(department) {
            when (it.department) {
                "sales" -> "eng"
                "rev2-sales" -> "sales"
                else -> it.department
            }
        }
    }

    private val members = "office#access"

    /** Makes n-0 a member of the context's access walks, serving [schema] of the document. */
    private suspend fun LeaseStore.serving(schema: String) =
        heartbeat("service", "n-0", "n-0", 30.seconds, setOf("document@${AccessSchema.hashOf(schema)}"), members)

    private suspend fun executeAndFollow(
        log: InMemoryEventLog,
        stamping: AccessStamping,
        executeAs: AggregateModel<*>,
        id: String,
        version: Int,
        moveTo: String,
    ) {
        val ref = type.ref("tenant", id)
        Kernel(log).execute(
            executeAs,
            Command("c-$id-$version", "r-$id-$version", ref, Move(moveTo), scope = Scope("alice")),
        )
        val entry = log.readEntries(ref).toList().last()
        val subscription = stamping.subscription
        subscription.handle(subscription.decoder.decode(entry.stream, entry.position, null))
    }

    private fun rev2Walking(log: InMemoryEventLog, leases: InMemoryLeaseStore, node: String = "n-1") =
        AccessWalking(
            "office", LeaseGroup.of("service", "office"), node, listOf(rev2), Kernel(log), {
                log
            }, leases, options, time = walkTime,
        )

    private fun rev2Stamping(log: InMemoryEventLog, walking: AccessWalking) =
        AccessStamping("office", listOf(rev2), Kernel(log), { log }, options, walking)

    @Test
    fun `a walk's re-stamp invalidates the follower's memory on the same node so the next commit stamps history`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            val rev1Schema = AccessSchema.of(model)
            val walking = rev2Walking(log, leases, node = "n-1")
            val stamping = rev2Stamping(log, walking)

            // Rev-1 is active; it commits d-1@1 with department=sales and rev-2's follower remembers (1, sales).
            leases.serving(rev1Schema)
            executeAndFollow(log, stamping, model, "d-1", 1, "sales")
            log.claim(type, AccessWalk(rev1Schema, mapOf(0 to 1L), completed = true), expected = null)

            // Rev-1 stops; Rev-2 walks and re-stamps d-1@1 with department=eng.
            leases.leave("service", "n-0", members)
            walking.maintain().assert().isFalse()
            history(log, "d-1").assert().containsExactly(access("eng"))

            // Commit d-1@2 changes state so Rev-2 derives department=sales; follower must compare eng, not stale sales.
            executeAndFollow(log, stamping, rev2, "d-1", 2, "rev2-sales")
            history(log, "d-1").assert().containsExactly(access("sales"), access("sales"))
        }

    @Test
    fun `a walk on one node invalidates the follower's memory on another node, before and after completion`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            val rev1Schema = AccessSchema.of(model)
            val nodeA = rev2Walking(log, leases, node = "n-1")
            val nodeB = rev2Walking(log, leases, node = "n-2")
            val nodeBStamping = rev2Stamping(log, nodeB)

            // Phase 1: Rev-1 commits d-1@1 while Node B's follower owns wow.access; Node A runs Rev-2's walk.
            leases.serving(rev1Schema)
            executeAndFollow(log, nodeBStamping, model, "d-1", 1, "sales")
            log.claim(type, AccessWalk(rev1Schema, mapOf(0 to 1L), completed = true), expected = null)
            nodeB.maintain().assert().isFalse()

            leases.leave("service", "n-0", members)
            nodeA.maintain().assert().isFalse()
            history(log, "d-1").assert().containsExactly(access("eng"))

            // Node B has not refreshed yet; d-1@2 arrives with sales and must stamp d-1@1.
            executeAndFollow(log, nodeBStamping, rev2, "d-1", 2, "rev2-sales")
            history(log, "d-1").assert().containsExactly(access("sales"), access("sales"))

            // Phase 2: Node B observes completion, then a delayed Rev-1 node crosses W1 and writes d-2@1 (sales)
            // before Node B sees the crossing. Node A runs W2; Node B sees W2 complete, then follows d-2@2 (sales).
            nodeB.maintain().assert().isFalse()
            nodeB.pending(type).assert().isFalse()

            leases.serving(rev1Schema)
            executeAndFollow(log, nodeBStamping, model, "d-2", 1, "sales")
            nodeA.maintain().assert().isFalse()
            nodeB.maintain().assert().isFalse()

            leases.leave("service", "n-0", members)
            nodeA.maintain().assert().isFalse()
            history(log, "d-2").assert().containsExactly(access("eng"))

            nodeB.maintain().assert().isFalse()
            nodeB.pending(type).assert().isFalse()
            executeAndFollow(log, nodeBStamping, rev2, "d-2", 2, "rev2-sales")
            history(log, "d-2").assert().containsExactly(access("sales"), access("sales"))
        }

    @Test
    fun `stampCurrent after a completed walk invalidates the follower's memory for that aggregate`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            val walking = rev2Walking(log, leases, node = "n-1")
            val stamping = rev2Stamping(log, walking)

            // Walk already completed for rev2.
            executeAndFollow(log, stamping, model, "d-1", 1, "sales")
            log.claim(type, AccessWalk(AccessSchema.of(rev2), mapOf(0 to 1L), completed = true), expected = null)
            walking.maintain().assert().isFalse()
            walking.pending(type).assert().isFalse()

            // Re-cache d-1@2 as sales (from older node) while pending == false, then stampCurrent re-stamps 1..2 as eng.
            executeAndFollow(log, stamping, model, "d-1", 2, "sales")
            walking.stampCurrent(rev2, type.ref("tenant", "d-1"), Cause.WALK)
            history(log, "d-1").assert().containsExactly(access("eng"), access("eng"))

            // Next commit derives sales: must compare against eng from the log and stamp 1..2 with sales.
            executeAndFollow(log, stamping, rev2, "d-1", 3, "rev2-sales")
            history(log, "d-1").assert().containsExactly(access("sales"), access("sales"), access("sales"))
        }

    @Test
    fun `target registers walk pending observer and receives forget notifications on walk transitions`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            val walking = rev2Walking(log, leases, node = "n-1")
            val forgotten = ArrayList<AggregateType>()
            var pendingProbe: (() -> Boolean)? = null
            val target = object : AccessStamps {
                override suspend fun stamp(
                    ref: AggregateRef,
                    access: Map<String, Any?>,
                    asOf: Int,
                    from: Int,
                    until: Int,
                ): Int = 0

                override fun forget(type: AggregateType) {
                    forgotten += type
                }

                override fun observeWalk(pending: () -> Boolean) {
                    pendingProbe = pending
                }
            }
            walking.target(type, target)
            val probe = checkNotNull(pendingProbe)
            probe().assert().isTrue()

            // Completing the walk notifies the target and flips pending to false.
            Kernel(log).execute(
                model,
                Command("c-1", "r-1", type.ref("tenant", "d-1"), Move("sales"), scope = Scope("alice")),
            )
            walking.maintain().assert().isFalse()
            probe().assert().isFalse()
            forgotten.assert().contains(type)

            // Seeing an older schema cross triggers forget again and flips pending back to true.
            val rev1Schema = AccessSchema.of(model)
            forgotten.clear()
            leases.serving(rev1Schema)
            walking.maintain().assert().isFalse()
            probe().assert().isTrue()
            forgotten.assert().containsExactly(type)
        }
}
