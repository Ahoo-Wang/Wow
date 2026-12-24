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
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.snapshot.LogProgress
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.observation.ObservedEvent.AccessStamped.Cause
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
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

    /** The document as a version that declares no attribute: the owner and the space alone are its streams'. */
    private val undeclared = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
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

    /** Follows every stream of [id], as the log holds them now. */
    private suspend fun AccessStamping.follows(log: InMemoryEventLog, id: String) =
        log.readEntries(type.ref("tenant", id)).toList().forEach {
            subscription.handle(subscription.decoder.decode(it.stream, it.position, null))
        }

    private fun rev2Walking(log: InMemoryEventLog, leases: InMemoryLeaseStore, node: String = "n-1") =
        AccessWalking(
            "office", LeaseGroup.of("service", "office"), node, listOf(rev2), Kernel(log), {
                log
            }, leases, options, time = walkTime,
        )

    private fun rev2Stamping(log: InMemoryEventLog, walking: AccessWalking) =
        AccessStamping("office", listOf(rev2), Kernel(log), { log }, options, walking)

    /** Runs [this] past the time in which a node that started compares with the log alone. */
    private suspend fun AccessWalking.settled() {
        maintain()
        walkTime += options.memberTtl
        maintain()
        unsettled(type).assert().isFalse()
    }

    @Test
    fun `a node that started once another schema's last node had left compares a commit with what the log holds`(): Unit =
        runBlocking {
            for (refreshed in listOf(false, true)) {
                val log = InMemoryEventLog()
                val leases = InMemoryLeaseStore()
                val nodeA = rev2Walking(log, leases, node = "n-1")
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

                // Node B starts, reads the walk completed and follows d-1@2; Node A then walks once more.
                val nodeB = rev2Walking(log, leases, node = "n-2")
                nodeB.maintain().assert().isFalse()
                nodeB.pending(type).assert().isFalse()
                val stamping = rev2Stamping(log, nodeB)
                stamping.follows(log, "d-1")
                nodeA.maintain().assert().isFalse()
                history(log, "d-1").assert().containsExactly(access("eng"), access("eng"))

                if (refreshed) {
                    nodeB.maintain().assert().isFalse()
                    nodeB.ownWalk(type).assert().isEqualTo(log.walk(type))
                }
                executeAndFollow(log, stamping, rev2, "d-1", 3, "rev2-sales")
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
            suspend fun passes() =
                checkpoints.saveAll(
                    CheckpointGroup.of(group),
                    listOf(Checkpoint.of(AccessStamping.NAME, 0, checkNotNull(log.head(0)))),
                )
            // A run walks a page of one aggregate, then its deadline passed.
            val paged = object : EventLog by log, AccessWalks by log {
                override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
                    log.aggregates(type, after, 1).also { walkTime += options.interval }
            }
            val (nodeA, nodeB) = listOf("n-1", "n-2").map { node ->
                AccessWalking(
                    "office", group, node, listOf(rev2), Kernel(log), { paged }, leases, options,
                    time = walkTime,
                    progressOf = { LogProgress(group, log, checkpoints, InMemoryFailureLedger()) },
                )
            }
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

            // Node B starts, and is past its first runs before wow.access, which lags, reads d-1@2 on it.
            nodeA.maintain()
            nodeB.maintain()
            walkTime += options.memberTtl
            repeat(2) { nodeA.maintain() }
            nodeB.maintain()
            val stamping = rev2Stamping(log, nodeB)
            stamping.subscription.handle(stamping.subscription.decoder.decode(second.stream, second.position, null))
            passes()
            repeat(6) { nodeA.maintain() }
            history(log, "d-1").assert().containsExactly(access("eng"), access("eng"))

            nodeB.maintain()
            listOf(nodeA, nodeB).forEach { it.pending(type).assert().isFalse() }
            executeAndFollow(log, stamping, rev2, "d-1", 3, "rev2-sales")
            history(log, "d-1").assert().containsExactly(access("sales"), access("sales"), access("sales"))
        }

    @Test
    fun `a node reads a completed walk again until a member's time passed since its first run, then no more`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val reads = AtomicInteger()
            var down = false
            val counted = object : EventLog by log, AccessWalks by log {
                override suspend fun walk(type: AggregateType): AccessWalk? {
                    if (down) throw StorageUnavailableException("The store is down.")
                    reads.incrementAndGet()
                    return log.walk(type)
                }
            }
            unstamped(log, listOf("d-1"), "sales")
            log.claim(type, AccessWalk(AccessSchema.of(model), mapOf(0 to 1L), completed = true), expected = null)
            val walking = walkingOf(counted)
            walking.unsettled(type).assert().isTrue()
            repeat(2) { walking.maintain().assert().isFalse() }
            walkTime += options.memberTtl - 1.seconds
            walking.maintain().assert().isFalse()
            reads.get().assert().isEqualTo(3)
            // Its walk is completed all along: only what it remembers waits.
            walking.pending(type).assert().isFalse()
            walking.unsettled(type).assert().isTrue()

            // A run that fails to read it leaves it so.
            walkTime += 1.seconds
            down = true
            runCatching { walking.maintain() }.isFailure.assert().isTrue()
            walking.unsettled(type).assert().isTrue()
            down = false
            repeat(3) { walking.maintain().assert().isFalse() }
            reads.get().assert().isEqualTo(4)
            walking.unsettled(type).assert().isFalse()
        }

    /**
     * The reads of the log the follower makes for each of five commits of one aggregate of [followed], on a node that
     * just started and is past its first runs from the third commit on.
     */
    private suspend fun readsPerCommit(followed: AggregateModel<Document>): List<Int> {
        val log = Recording(InMemoryEventLog())
        val walking = AccessWalking(
            "office", LeaseGroup.of("service", "office"), "n-1", listOf(followed), Kernel(log), { log },
            InMemoryLeaseStore(), options, time = walkTime,
        )
        val stamping = AccessStamping("office", listOf(followed), Kernel(log), { log }, options, walking)
        // The commit that makes the type's store records its walk completed.
        walking.serve()
        return (1..5).map { version ->
            val ref = type.ref("tenant", "d-1")
            val command = Command("c-$version", "r-$version", ref, Move("sales"), scope = Scope("alice"))
            Kernel(log.log).execute(followed, command)
            if (version == 3) walking.settled() else walking.maintain().assert().isFalse()
            walking.pending(type).assert().isFalse()
            val entry = log.log.readEntries(ref).toList().last()
            log.calls.clear()
            stamping.subscription.handle(stamping.subscription.decoder.decode(entry.stream, entry.position, null))
            log.calls.size
        }
    }

    @Test
    fun `a commit costs the follower no read of the log, save of declared attributes on a node that just started`(): Unit =
        runBlocking {
            readsPerCommit(undeclared).assert().containsExactly(0, 0, 0, 0, 0)
            // The third looks for what the second left once more, and is remembered.
            readsPerCommit(model).assert().containsExactly(0, 1, 1, 0, 0)
        }

    /**
     * Follows, on a node that just started, two commits of a version that declares the department and two of one that
     * declares nothing, of [owners] in turn, while another node walks the aggregate after [walked] of the last four
     * steps (a commit, its following, the next); each commit is followed as committed when [handed] over, else as the
     * log holds it then. Returns the attributes the log ends with.
     */
    private suspend fun followedAround(owners: List<String>, walked: Int, handed: Boolean): List<Map<String, Any?>?> {
        val log = InMemoryEventLog()
        val leases = InMemoryLeaseStore()
        val (started, other) = listOf("n-2", "n-1").map { node ->
            AccessWalking(
                "office", LeaseGroup.of("service", "office"), node, listOf(undeclared), Kernel(log), { log }, leases,
                options, time = walkTime,
            )
        }
        val subscription =
            AccessStamping("office", listOf(undeclared), Kernel(log), { log }, options, started).subscription
        val ref = type.ref("tenant", "d-1")
        val bare = InMemoryEventLog().also { unstamped(it, listOf("d-1"), "a", "b", "c", "d") }
        var step = -4
        suspend fun step(work: suspend () -> Unit) {
            work()
            if (++step == walked) other.stampCurrent(undeclared, ref, Cause.WALK)
        }
        bare.read(ref).toList().zip(owners.map { Scope(it) }) { stream, scope ->
            val declared = if (stream.version <= 2) mapOf("department" to "hr") else emptyMap()
            stream.copyWith(scope = scope, access = AccessValues.ofStream(declared, scope))
        }.forEach { stream ->
            step { log.append(stream) }
            if (stream.version == 1) {
                log.claim(type, AccessWalk(AccessSchema.of(undeclared), emptyMap(), completed = true), expected = null)
                started.maintain().assert().isFalse()
            }
            started.pending(type).assert().isFalse()
            step {
                val entry = log.readEntries(ref, stream.version, stream.version).toList().single()
                val read = if (handed) stream else entry.stream
                subscription.handle(subscription.decoder.decode(read, entry.position, null))
            }
        }
        return history(log, "d-1")
    }

    @Test
    fun `what a follower remembers of the owner and the space stays right while a walk it does not know of runs`(): Unit =
        runBlocking {
            // Each way the owner goes from alice through three more commits, or stays.
            val ways = (0..7).map { way -> listOf("alice") + (0..2).map { if (way shr it and 1 == 0) "alice" else "bob" } }
            for (owners in ways) {
                for (step in 0..9) {
                    val (walked, handed) = step / 2 to (step % 2 == 0)
                    followedAround(owners, walked, handed).distinct().assert()
                        .describedAs { "$owners, walked after $walked, handed over: $handed" }
                        .containsExactly(AccessValues.ofStream(emptyMap(), Scope(owners.last())))
                }
            }
        }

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
            nodeB.settled()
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
            walking.settled()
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

            // Completing the walk notifies the target; the probe turns false once the node is past its first runs.
            Kernel(log).execute(
                model,
                Command("c-1", "r-1", type.ref("tenant", "d-1"), Move("sales"), scope = Scope("alice")),
            )
            walking.maintain().assert().isFalse()
            forgotten.assert().contains(type)
            probe().assert().isTrue()
            walking.settled()
            probe().assert().isFalse()

            // Seeing an older schema cross triggers forget again and flips pending back to true.
            val rev1Schema = AccessSchema.of(model)
            forgotten.clear()
            leases.serving(rev1Schema)
            walking.maintain().assert().isFalse()
            probe().assert().isTrue()
            forgotten.assert().containsExactly(type)
        }
}
