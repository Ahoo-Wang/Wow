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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.snapshot.LogProgress
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.observation.ObservedEvent.AccessStamped.Cause
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Epoch-fenced invalidation of [AccessStamping]'s per-aggregate attribute cache: entries written under this node's
 * current claim epoch hit the fast path without reading the log or control record, while any epoch mismatch re-checks
 * the walk record so a walk re-stamp on this node or another node never leaves stale cached attributes.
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

    private val members = "office#model"

    /** Makes n-0 a member of the context's model membership, serving [schema] of the document. */
    private suspend fun LeaseStore.serving(schema: String) = heartbeat(
        "service",
        "n-0",
        "n-0",
        30.seconds,
        setOf(ModelMembership.groupOf(type, 1, schema)),
        members,
    )

    private suspend fun executeAndFollow(
        log: InMemoryEventLog,
        stamping: AccessStamping,
        executeAs: AggregateModel<*>,
        id: String,
        version: Int,
        moveTo: String,
        epoch: Int = 0,
    ) {
        val ref = type.ref("tenant", id)
        Kernel(log, accessEpochs = { epoch }).execute(
            executeAs,
            Command("c-$id-$version", "r-$id-$version", ref, Move(moveTo), scope = Scope("alice")),
        )
        val entry = log.readEntries(ref).toList().last()
        val subscription = stamping.subscription
        subscription.handle(subscription.decoder.decode(entry.stream, entry.position, null))
    }

    /** Follows every stream of [id], as the log holds them now. */
    private suspend fun AccessStamping.follows(log: InMemoryEventLog, id: String) =
        log.readEntries(type.ref("tenant", id)).toList().forEach {
            subscription.handle(subscription.decoder.decode(it.stream, it.position, null))
        }

    private fun rev2Walking(log: InMemoryEventLog, leases: InMemoryLeaseStore, node: String = "n-1") =
        accessWalkingWithMembership(
            "office",
            LeaseGroup.of("service", "office"),
            node,
            listOf(rev2),
            Kernel(log),
            { log },
            leases,
            options,
            time = walkTime,
        )

    private fun rev2Stamping(log: InMemoryEventLog, walking: AccessWalking) =
        AccessStamping("office", listOf(rev2), Kernel(log), { log.accessWalks }, options, walking)

    @Test
    fun `a node that started once another schema's last node had left compares a commit with what the log holds`(): Unit =
        runBlocking {
            for (refreshed in listOf(false, true)) {
                val log = InMemoryEventLog()
                val leases = InMemoryLeaseStore()
                val nodeA = rev2Walking(log, leases, node = "n-1")
                nodeA.enterMembership(noHeartbeats)
                executeAndFollow(log, rev2Stamping(log, nodeA), rev2, "d-1", 1, "rev2-sales")
                nodeA.maintain().assert().isFalse()
                nodeA.pending(type).assert().isFalse()

                // A node of the older revision comes back, commits d-1@2 as sales and leaves; Node A saw it.
                leases.serving(AccessSchema.of(model))
                nodeA.maintain().assert().isFalse()
                Kernel(log).execute(
                    model,
                    Command("c-2", "r-2", type.ref("tenant", "d-1"), Move("sales"), scope = Scope("alice")),
                )
                leases.leave("service", "n-0", members)

                // Node B starts, follows d-1@2; Node A then walks once more at the next epoch.
                val nodeB = rev2Walking(log, leases, node = "n-2")
                nodeB.enterMembership(noHeartbeats)
                nodeB.maintain().assert().isFalse()
                val stamping = rev2Stamping(log, nodeB)
                stamping.follows(log, "d-1")
                nodeA.maintain().assert().isFalse()
                history(log, "d-1").assert().containsExactly(access("eng"), access("eng"))

                if (refreshed) {
                    nodeB.maintain().assert().isFalse()
                    nodeB.ownWalk(type).assert().isEqualTo(log.accessWalks.walk(type))
                }
                val ownEpoch = nodeB.epochs.get(type)
                executeAndFollow(log, stamping, rev2, "d-1", 3, "rev2-sales", epoch = ownEpoch)
                history(log, "d-1").assert().containsExactly(access("sales"), access("sales"), access("sales"))
            }
        }

    @Test
    fun `a node that started while a crossed walk ran compares a commit with what the one claimed again left`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val leases = InMemoryLeaseStore()
            val group = LeaseGroup.of("service", "office")
            val checkpoints = InMemoryCheckpointStore()
            suspend fun passes() = checkpoints.saveAll(
                CheckpointGroup.of(group),
                listOf(Checkpoint.of(AccessStamping.NAME, 0, checkNotNull(log.head(0)))),
            )
            val paged = object : WalkLog(log) {
                override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
                    super.aggregates(type, after, 1).also { walkTime += options.interval }
            }
            val (nodeA, nodeB) = listOf("n-1", "n-2").map { node ->
                accessWalkingWithMembership(
                    "office",
                    group,
                    node,
                    listOf(rev2),
                    Kernel(log),
                    { paged },
                    leases,
                    options,
                    time = walkTime,
                    progressOf = { LogProgress(group, log, checkpoints, InMemoryFailureLedger()) },
                )
            }
            nodeA.enterMembership(noHeartbeats)
            executeAndFollow(log, rev2Stamping(log, nodeA), model, "d-1", 1, "sales")
            unstamped(log, listOf("d-2", "d-3", "d-4"), "hr")
            passes()
            nodeA.maintain().assert().isTrue()
            history(log, "d-1").assert().containsExactly(access("eng"))

            // While the walk is under way, a node of the older revision commits d-1@2 as sales, and leaves.
            leases.serving(AccessSchema.of(model))
            nodeA.maintain().assert().isTrue()
            val ref = type.ref("tenant", "d-1")
            Kernel(log).execute(model, Command("c-2", "r-2", ref, Move("sales"), scope = Scope("alice")))
            val second = log.readEntries(ref).toList().last()
            leases.leave("service", "n-0", members)

            // Node B starts before wow.access reads d-1@2 on it.
            nodeB.enterMembership(noHeartbeats)
            nodeA.maintain()
            nodeB.maintain()
            val stamping = rev2Stamping(log, nodeB)
            stamping.subscription.handle(stamping.subscription.decoder.decode(second.stream, second.position, null))
            passes()
            repeat(8) { nodeA.maintain() }
            history(log, "d-1").assert().containsExactly(access("eng"), access("eng"))

            nodeB.maintain()
            listOf(nodeA, nodeB).forEach { it.pending(type).assert().isFalse() }
            executeAndFollow(log, stamping, rev2, "d-1", 3, "rev2-sales", epoch = nodeB.epochs.get(type))
            history(log, "d-1").assert().containsExactly(access("sales"), access("sales"), access("sales"))
        }

    @Test
    fun `commits stamped at this node's own claim epoch hit the fast path with zero log reads`(): Unit = runBlocking {
        val log = Recording(InMemoryEventLog())
        val walking = accessWalkingWithMembership(
            "office",
            LeaseGroup.of("service", "office"),
            "n-1",
            listOf(model),
            Kernel(log),
            { log },
            InMemoryLeaseStore(),
            options,
            time = walkTime,
        )
        val stamping = AccessStamping("office", listOf(model), Kernel(log), { log.accessWalks }, options, walking)
        walking.serve()
        walking.enterMembership(noHeartbeats)

        val ref = type.ref("tenant", "d-1")
        // First commit creates the store (recording walk at epoch 1) and teaches walking the own epoch.
        Kernel(log.log).execute(model, Command("c-1", "r-1", ref, Move("sales"), scope = Scope("alice")))
        walking.maintain().assert().isFalse()
        val ownEpoch = walking.epochs.get(type)
        ownEpoch.assert().isEqualTo(1)
        val first = log.log.readEntries(ref, 1, 1).toList().single()
        stamping.subscription.handle(stamping.subscription.decoder.decode(first.stream, first.position, null))

        // Subsequent commits carry ownEpoch: fast path reads neither the log nor the walk record.
        val reads = (2..5).map { version ->
            Kernel(log.log, accessEpochs = walking.epochs::get).execute(
                model,
                Command("c-$version", "r-$version", ref, Move("sales"), scope = Scope("alice")),
            )
            val entry = log.log.readEntries(ref, version, version).toList().single()
            log.calls.clear()
            stamping.subscription.handle(stamping.subscription.decoder.decode(entry.stream, entry.position, null))
            log.calls.size
        }
        reads.assert().containsExactly(0, 0, 0, 0)
    }

    @Test
    fun `a walk's re-stamp invalidates the follower's memory on the same node so the next commit stamps history`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            val rev1Schema = AccessSchema.of(model)
            val walking = rev2Walking(log, leases, node = "n-1")
            val stamping = rev2Stamping(log, walking)

            // Rev-1 is active; it commits d-1@1 with department=sales and rev-2's follower sees it.
            leases.serving(rev1Schema)
            executeAndFollow(log, stamping, model, "d-1", 1, "sales")
            log.accessWalks.replace(
                type,
                null,
                AccessWalk.first(rev1Schema, mapOf(0 to 1L), completed = true)
            ).assert().isTrue()

            // Rev-1 stops; Rev-2 walks and re-stamps d-1@1 with department=eng at epoch 2.
            leases.leave("service", "n-0", members)
            walking.enterMembership(noHeartbeats)
            walking.maintain().assert().isFalse()
            history(log, "d-1").assert().containsExactly(access("eng"))

            // Commit d-1@2 derives department=sales under epoch 2; follower must compare eng, not stale sales.
            executeAndFollow(log, stamping, rev2, "d-1", 2, "rev2-sales", epoch = walking.epochs.get(type))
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
            log.accessWalks.replace(
                type,
                null,
                AccessWalk.first(rev1Schema, mapOf(0 to 1L), completed = true)
            ).assert().isTrue()
            nodeB.enterMembership(noHeartbeats)
            nodeB.maintain().assert().isFalse()

            leases.leave("service", "n-0", members)
            nodeA.enterMembership(noHeartbeats)
            nodeA.maintain().assert().isFalse()
            history(log, "d-1").assert().containsExactly(access("eng"))

            // Node B has not refreshed yet; d-1@2 arrives with sales and must stamp d-1@1.
            executeAndFollow(log, nodeBStamping, rev2, "d-1", 2, "rev2-sales", epoch = nodeA.epochs.get(type))
            history(log, "d-1").assert().containsExactly(access("sales"), access("sales"))

            // Phase 2: Node B observes completion, then a delayed Rev-1 node crosses W1 and writes d-2@1 (sales).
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
            executeAndFollow(log, nodeBStamping, rev2, "d-2", 2, "rev2-sales", epoch = nodeB.epochs.get(type))
            history(log, "d-2").assert().containsExactly(access("sales"), access("sales"))
        }

    @Test
    fun `stampCurrent after a completed walk leaves later commits comparing against the re-stamped attributes`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            val walking = rev2Walking(log, leases, node = "n-1")
            val stamping = rev2Stamping(log, walking)

            executeAndFollow(log, stamping, model, "d-1", 1, "sales")
            log.accessWalks.replace(
                type,
                null,
                AccessWalk.first(AccessSchema.of(rev2), mapOf(0 to 1L), completed = true)
            )
            walking.enterMembership(noHeartbeats)
            walking.maintain().assert().isFalse()
            walking.pending(type).assert().isFalse()

            // Older node commits d-1@2 with epoch 0, then stampCurrent re-stamps 1..2 as eng under rev2's epoch.
            executeAndFollow(log, stamping, model, "d-1", 2, "sales", epoch = 0)
            walking.stampCurrent(rev2, type.ref("tenant", "d-1"), Cause.WALK)
            history(log, "d-1").assert().containsExactly(access("eng"), access("eng"))

            // Next commit derives sales: must compare against eng from the log and stamp 1..2 with sales.
            executeAndFollow(log, stamping, rev2, "d-1", 3, "rev2-sales", epoch = walking.epochs.get(type))
            history(log, "d-1").assert().containsExactly(access("sales"), access("sales"), access("sales"))
        }
}
