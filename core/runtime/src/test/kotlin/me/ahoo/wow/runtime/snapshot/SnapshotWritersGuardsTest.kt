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

package me.ahoo.wow.runtime.snapshot

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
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
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.hours

/**
 * Rolling-configuration, subscription-switch, seed-order, multi-log-group, and backfill-generation guards for
 * [SnapshotWriters] and [SnapshotRefills] (#10376).
 */
class SnapshotWritersGuardsTest {
    data class Add(val amount: Int)
    data class Added(val amount: Int)

    class Counter {
        var total = 0
    }

    private val counter: AggregateModel<Counter> = aggregate<Counter>(CONTEXT, "counter") {
        initial { Counter() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added> { total += it.amount }
    }
    private val type = AggregateType(CONTEXT, "counter")
    private val log = InMemoryEventLog(PARTITIONS)
    private val codec = EventCodec()
    private val kernel = Kernel(log, codec)
    private val leases = InMemoryLeaseStore()
    private val checkpoints = InMemoryCheckpointStore()
    private val ledger = InMemoryFailureLedger()
    private val stores: Map<String, SnapshotStore> = listOf("a", "b").associateWith { InMemorySnapshotStore() }
    private var commits = 0

    private fun node(
        name: String,
        default: String,
        own: String = default,
        copy: String? = null,
        progress: List<LogProgress> = listOf(LogProgress(GROUP, log, checkpoints, ledger)),
    ) = snapshotMaintenanceWithMembership(
        CONTEXT,
        GROUP,
        name,
        listOf(counter),
        SnapshotTargets(default, stores, fallback = SnapshotPlacement(own, copy)),
        kernel,
        codec,
        log,
        leases,
        progress,
        SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
    )

    private suspend fun heads(target: InMemoryEventLog = log): List<Long> =
        (0 until target.partitions).map { target.head(it) ?: 0L }

    private suspend fun commit(target: InMemoryEventLog = log, targetKernel: Kernel = kernel) {
        val before = heads(target)
        while (heads(target).zip(before).any { (now, then) -> now == then }) {
            val id = "c-${commits++}"
            targetKernel.execute(counter, Command("cmd-$id", "req-$id", type.ref("tenant", id), Add(1)))
        }
    }

    private suspend fun commitOne(id: String) {
        kernel.execute(counter, Command("cmd-$id", "req-$id", type.ref("tenant", id), Add(1)))
    }

    private suspend fun atHeads(
        subscription: String,
        targetLog: InMemoryEventLog = log,
        kept: CheckpointStore = checkpoints,
        group: CheckpointGroup = LOG,
    ) {
        val reached = (0 until targetLog.partitions).mapNotNull { partition ->
            targetLog.head(partition)?.let { Checkpoint.of(subscription, partition, it) }
        }
        kept.saveAll(group, reached)
    }

    private suspend fun table(store: String): SnapshotTable = checkNotNull(stores.getValue(store).rebuilds.table(type))

    private suspend fun runNode(maintenance: SnapshotMaintenance, vararg subscriptions: String) {
        maintenance.prepareWithMembership()
        subscriptions.forEach { atHeads(it) }
        repeat(2) { maintenance.maintain() }
        maintenance.membership.leave()
    }

    @Test
    fun `promoting a copy beside a live old-config node stays rebuilding until the old node stops`(): Unit =
        runBlocking {
            commit()
            val old = node("old-1", default = "a", copy = "b")
            old.prepareWithMembership()
            atHeads(SNAPSHOT)
            atHeads("$SNAPSHOT:b")
            repeat(2) { old.maintain() }
            table("b").backfilled.assert().isTrue()

            // New node promotes `b` to default while `old-1` is still live: seeded at heads, yet cannot mark yet.
            val promoted = node("new-1", default = "b")
            promoted.prepareWithMembership().map { it.name }.assert().containsExactly("wow.snapshot:b#counter@2")
            promoted.rebuilding(type).assert().isTrue()
            repeat(2) { promoted.maintain() }
            table("b").backfilled.assert().isFalse()
            promoted.rebuilding(type).assert().isTrue()

            // Another commit lands while `old-1` was live, then `old-1` stops and both backfill and store subscription
            // pass the new head.
            commit()
            old.membership.leave()
            atHeads(SNAPSHOT)
            atHeads("wow.snapshot:b#counter@2")
            repeat(2) { promoted.maintain() }
            table("b").backfilled.assert().isTrue()
            promoted.rebuilding(type).assert().isFalse()
        }

    @Test
    fun `a backfill started during a rolling restart waits for the store subscription to catch up too`(): Unit =
        runBlocking {
            commit()
            val old = node("old-1", default = "a")
            old.prepareWithMembership()
            atHeads(SNAPSHOT)
            repeat(2) { old.maintain() }

            // Rolling restart adds copy `b` while `old-1` is still live: `firstFill` chooses BACKFILL even though
            // `wow.snapshot:b` has no checkpoints yet.
            val rolling = node("new-1", default = "a", copy = "b")
            rolling.prepareWithMembership().map { it.name }.assert().containsExactly("wow.snapshot:b#counter")
            old.membership.leave()

            // Backfill reaches heads first while `wow.snapshot:b` is still behind: table must stay rebuilding.
            atHeads("wow.snapshot:b#counter")
            repeat(2) { rolling.maintain() }
            table("b").backfilled.assert().isFalse()
            rolling.rebuilding(type).assert().isTrue()

            // Once `wow.snapshot:b` also reaches heads, the table is marked backfilled.
            atHeads("$SNAPSHOT:b")
            repeat(2) { rolling.maintain() }
            table("b").backfilled.assert().isTrue()
            rolling.rebuilding(type).assert().isFalse()
        }

    @Test
    fun `returning A to B to A with an empty partition stays rebuilding while the B node is live`(): Unit =
        runBlocking {
            commitOne("single-1")
            // Confirm at least one partition is still empty.
            (0 until PARTITIONS).any { log.head(it) == null }.assert().isTrue()
            runNode(node("n-1", default = "a"), SNAPSHOT)
            table("a").backfilled.assert().isTrue()

            val onB = node("n-2", default = "b")
            onB.prepareWithMembership()
            atHeads(SNAPSHOT)
            atHeads("wow.snapshot:b#counter")
            repeat(2) { onB.maintain() }

            // Return to `a` while `onB` is still alive: even after catching up the non-empty partition, cannot mark.
            val back = node("n-3", default = "a")
            back.prepareWithMembership().map { it.name }.assert().containsExactly("wow.snapshot:a#counter@2")
            atHeads("wow.snapshot:a#counter@2")
            repeat(2) { back.maintain() }
            table("a").backfilled.assert().isFalse()
            back.rebuilding(type).assert().isTrue()

            onB.membership.leave()
            repeat(2) { back.maintain() }
            table("a").backfilled.assert().isTrue()
            back.rebuilding(type).assert().isFalse()
        }

    @Test
    fun `first claim on an empty log beside another store config uses backfill and does not mark at once`(): Unit =
        runBlocking {
            val onA = node("n-1", default = "a")
            onA.prepareWithMembership()

            val onB = node("n-2", default = "b")
            onB.prepareWithMembership().map { it.name }.assert().containsExactly("wow.snapshot:b#counter")
            table("b").fill.assert().isEqualTo(SnapshotFill.BACKFILL)
            table("b").backfilled.assert().isFalse()
            onB.rebuilding(type).assert().isTrue()
            repeat(2) { onB.maintain() }
            table("b").backfilled.assert().isFalse()

            onA.membership.leave()
            repeat(2) { onB.maintain() }
            table("b").backfilled.assert().isTrue()
        }

    @Test
    fun `returning to a former default store under own or copy key with no checkpoints answers rebuilding`(): Unit =
        runBlocking {
            commit()
            runNode(node("n-1", default = "a"), SNAPSHOT)
            table("a").backfilled.assert().isTrue()

            commit()
            runNode(node("n-2", default = "b"), SNAPSHOT, "wow.snapshot:b#counter")

            // Return to `a` via `.snapshot.store = a` while default stays `b`: `wow.snapshot:a` has no checkpoints.
            val backOwn = node("n-3", default = "b", own = "a")
            backOwn.prepareWithMembership().assert().isEmpty()
            table("a").let {
                it.backfilled.assert().isFalse()
                it.fill.assert().isEqualTo(SnapshotFill.SUBSCRIPTION)
            }
            backOwn.rebuilding(type).assert().isTrue()

            atHeads("$SNAPSHOT:a")
            repeat(2) { backOwn.maintain() }
            table("a").backfilled.assert().isTrue()
            backOwn.rebuilding(type).assert().isFalse()
        }

    @Test
    fun `copy promotion checks parked entries after loading checkpoints and falls back to log start`(): Unit =
        runBlocking {
            commit()
            runNode(node("n-1", default = "a", copy = "b"), SNAPSHOT, "$SNAPSHOT:b")

            // Simulate a live node parking an aggregate right after the copy's checkpoint is loaded.
            val parkingOnLoad = object : CheckpointStore by checkpoints {
                private var parked = false
                override suspend fun loadCheckpoint(group: CheckpointGroup, subscription: String, partition: Int) =
                    checkpoints.loadCheckpoint(group, subscription, partition).also {
                        if (!parked && subscription == "$SNAPSHOT:b") {
                            parked = true
                            val copy = SubscriptionId(CONTEXT, "$SNAPSHOT:b")
                            ParkedAggregates(ledger)
                                .park(ParkedAggregate.of(copy, type.ref("tenant", "c-0"), partition, 1, "raced", 0L))
                        }
                    }
            }

            val promoted = node(
                "n-2",
                default = "b",
                progress = listOf(LogProgress(GROUP, log, parkingOnLoad, ledger)),
            )
            promoted.prepareWithMembership().map { it.name }.assert().containsExactly("wow.snapshot:b#counter@2")
            checkpoints.list(LOG, "wow.snapshot:b#counter@2").assert().isEmpty()
        }

    @Test
    fun `promoting a copy across two log groups seeds both, and a park in the second group starts from 0`(): Unit =
        runBlocking {
            val log2 = InMemoryEventLog(PARTITIONS)
            val kernel2 = Kernel(log2, codec)
            val checkpoints2 = InMemoryCheckpointStore()
            val ledger2 = InMemoryFailureLedger()
            val group2 = LeaseGroup.of("service", "$CONTEXT-2")
            val logGroup2 = CheckpointGroup.of(group2)
            val twoGroups = listOf(
                LogProgress(GROUP, log, checkpoints, ledger),
                LogProgress(group2, log2, checkpoints2, ledger2),
            )

            commit(log, kernel)
            commit(log2, kernel2)
            val first = node("n-1", default = "a", copy = "b", progress = twoGroups)
            first.prepareWithMembership()
            atHeads(SNAPSHOT, log, checkpoints, LOG)
            atHeads(SNAPSHOT, log2, checkpoints2, logGroup2)
            atHeads("$SNAPSHOT:b", log, checkpoints, LOG)
            atHeads("$SNAPSHOT:b", log2, checkpoints2, logGroup2)
            repeat(2) { first.maintain() }
            first.membership.leave()

            // Promote `b` with nothing parked -> both groups seeded from `wow.snapshot:b`.
            val promoted = node("n-2", default = "b", progress = twoGroups)
            promoted.prepareWithMembership().map { it.name }.assert().containsExactly("wow.snapshot:b#counter@2")
            checkpoints.list(LOG, "wow.snapshot:b#counter@2").size.assert().isEqualTo(PARTITIONS)
            checkpoints2.list(logGroup2, "wow.snapshot:b#counter@2").size.assert().isEqualTo(PARTITIONS)
            atHeads("wow.snapshot:b#counter@2", log, checkpoints, LOG)
            atHeads("wow.snapshot:b#counter@2", log2, checkpoints2, logGroup2)
            repeat(2) { promoted.maintain() }
            promoted.membership.leave()

            // Switch back to `a` + copy `b`, park an aggregate ONLY in the second group's ledger, promote `b` again.
            val backToCopy = node("n-3", default = "a", copy = "b", progress = twoGroups)
            backToCopy.prepareWithMembership()
            atHeads("wow.snapshot:a#counter@2", log, checkpoints, LOG)
            atHeads("wow.snapshot:a#counter@2", log2, checkpoints2, logGroup2)
            atHeads("wow.snapshot:b#counter@3", log, checkpoints, LOG)
            atHeads("wow.snapshot:b#counter@3", log2, checkpoints2, logGroup2)
            repeat(2) { backToCopy.maintain() }
            backToCopy.membership.leave()

            val copy = SubscriptionId(CONTEXT, "$SNAPSHOT:b")
            ParkedAggregates(ledger2)
                .park(ParkedAggregate.of(copy, type.ref("tenant", "c-0"), 0, 1, "parked in second group", 0L))

            val promotedWithPark = node("n-4", default = "b", progress = twoGroups)
            promotedWithPark.prepareWithMembership().map { it.name }.assert().containsExactly(
                "wow.snapshot:b#counter@4"
            )
            checkpoints.list(LOG, "wow.snapshot:b#counter@4").assert().isEmpty()
            checkpoints2.list(logGroup2, "wow.snapshot:b#counter@4").assert().isEmpty()
        }

    @Test
    fun `an earlier-generation backfill stays inactive once a newer generation takes over`(): Unit = runBlocking {
        commit()
        atHeads(SNAPSHOT)
        val maintenance = node("n-1", default = "a")
        // Standby sees a gen-1 backfill (log already has checkpoints, table not yet backfilled).
        val gen1 = maintenance.prepareWithMembership(standby = true).single { it.name == "wow.snapshot:a#counter" }

        // Gen 1 catches up on another node, then another store takes over and leaves, so activation refills at gen 2.
        runNode(node("n-1b", default = "a"), SNAPSHOT, "wow.snapshot:a#counter")
        runNode(node("n-2", default = "b"), SNAPSHOT, "wow.snapshot:b#counter")
        val gen2 = maintenance.prepareWithMembership(standby = false).single { it.name == "wow.snapshot:a#counter@2" }

        // Handling an entry on the superseded gen-1 backfill must write nothing, while gen-2 writes the snapshot.
        val ref = type.ref("tenant", "c-0")
        val stream = log.read(ref, 1, 1).toList().single()
        gen1.subscription.handle(gen1.subscription.decoder.decode(stream, null, null))
        stores.getValue("a").load(ref).assert().isNull()

        gen2.subscription.handle(gen2.subscription.decoder.decode(stream, null, null))
        stores.getValue("a").load(ref)?.version.assert().isEqualTo(1)
    }

    private companion object {
        const val CONTEXT = "shop"
        const val SNAPSHOT = "wow.snapshot"
        const val PARTITIONS = 2
        val GROUP = LeaseGroup.of("service", "shop")
        val LOG: CheckpointGroup = CheckpointGroup.of(GROUP)
    }
}
