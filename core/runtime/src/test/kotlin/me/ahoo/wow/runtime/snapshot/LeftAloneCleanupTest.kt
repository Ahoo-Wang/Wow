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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.MaintenanceHealth
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Edge cases of [LeftOutFieldCollector] and [SnapshotMaintenance.leftAlone]: exact 128/129 cap boundary, bounded log
 * formatting, a scan of several runs told from its first one on, between nodes that contend for the rebuild lease too,
 * and clearing on a seal, epoch advance, table removal, deleted table record, foreign claim, and stop (including when
 * lease release fails).
 */
class LeftAloneCleanupTest : IncompleteSnapshotFixtures() {
    @Test
    fun `LeftOutFieldCollector keeps exactly 128 distinct fields and collapses on the 129th`() {
        val collector = LeftOutFieldCollector()
        val exact = (1..LeftAloneTable.MAX_FIELDS).map { "E:C.f%03d".format(it) }.toSet()
        collector.add(exact)
        collector.snapshot().assert().hasSize(LeftAloneTable.MAX_FIELDS)
        collector.snapshot().first().assert().isEqualTo("E:C.f001")
        collector.snapshot().last().assert().isEqualTo("E:C.f128")

        collector.add(setOf("E:C.f129"))
        collector.snapshot().assert().isEqualTo(LeftAloneTable.MANY)
    }

    @Test
    fun `formatForLog caps repeated log lines to 5 field names and appends remaining count`() {
        val five = (1..5).map { "E:C.f$it" }.toSet()
        LeftOutFieldCollector.formatForLog(five).assert().isEqualTo("E:C.f1, E:C.f2, E:C.f3, E:C.f4, E:C.f5")

        val seven = (1..7).map { "E:C.f$it" }.toSet()
        LeftOutFieldCollector.formatForLog(seven, "; see maintenance health").assert()
            .isEqualTo("E:C.f1, E:C.f2, E:C.f3, E:C.f4, E:C.f5, and 2 more; see maintenance health")

        LeftOutFieldCollector.formatForLog(LeftAloneTable.MANY).assert().isEqualTo("more than 128 fields (*)")
    }

    @Test
    fun `epoch advance or generation renewal under same model clears leftAlone and waits immediately`(): Unit =
        runBlocking {
            val n = Node("n", older).also { it.maintenance.prepareWithMembership() }
            val ref = placed("a")
            leftIncomplete(ref)

            n.round()
            n.maintenance.leftAlone().assert().hasSize(1)
            val replaysBefore = n.replaysOf(ref).size

            // Same (revision, accessSchema), newer epoch/generation (table renewed or reclaimed).
            val current = checkNotNull(store.memory.table(TYPE))
            val renewed = current.renewed(current.generation + 1)
            store.memory.replace(TYPE, current, renewed).assert().isTrue()

            // Without advancing time past the 1m wait, the next round clears waits and rebuilds immediately.
            n.round()
            n.replaysOf(ref).size.assert().isEqualTo(replaysBefore + 1)
        }

    /** Holds the table's rebuild lease for [peer], as while its own run goes on, during one round of this node. */
    private suspend fun Node.roundWhileHeldBy(peer: String) {
        leases.acquire(REBUILD_LEASE, 0, peer, 30.seconds).assert().isNotNull()
        round()
        leases.release(REBUILD_LEASE, 0, peer).assert().isTrue()
    }

    private fun Node.maintenanceStatus(): HealthStatus = MaintenanceHealth.of(maintenance.leftAlone()).status

    @Test
    fun `two older nodes that take the rebuild lease in turns should each scan every page and tell what they leave`():
        Unit = runBlocking {
        val options = SnapshotOptions(rebuildPageSize = 1, rebuildMaxPages = 1)
        val nodes = listOf("n", "m").associateWith { Node(it, older, options) }
        nodes.values.forEach { it.maintenance.prepareWithMembership() }
        val refs = listOf("a", "b", "c").map { placed(it) }
        refs.forEach { leftIncomplete(it) }
        val turns = nodes.map { (name, node) -> node to nodes.keys.single { it != name } }

        // A page a run: one for each snapshot, and one that finds no more. Every other run of a node meets its peer's.
        (1..refs.size + 1).forEach { run ->
            time += ROUND
            turns.forEach { (node, peer) ->
                node.roundWhileHeldBy(peer)
                node.round()
                val left = node.maintenance.leftAlone().single()
                left.incomplete.assert().isEqualTo(minOf(run, refs.size))
                left.fields.assert().containsExactly("OrderPlaced:${Placed::class.java.name}.discount")
                left.wait.assert().isEqualTo(if (run <= refs.size) Duration.ZERO else RebuildWaits.FIRST)
            }
        }

        nodes.values.forEach { node ->
            node.replays.map { it.first }.assert().containsExactlyElementsOf(refs.map { it.id })
            node.maintenance.leftAlone().single().stuckFor.assert().isEqualTo(ROUND * refs.size)
        }
        time += 15.minutes - ROUND * refs.size - 1.seconds
        nodes.values.forEach { it.maintenanceStatus().assert().isEqualTo(HealthStatus.UP) }
        time += 1.seconds
        nodes.values.forEach { it.maintenanceStatus().assert().isEqualTo(HealthStatus.DEGRADED) }

        // The next scan, a page into it, takes back nothing of what the last whole one told.
        nodes.values.forEach { node ->
            node.round()
            node.replays.assert().hasSize(refs.size + 1)
            node.maintenance.leftAlone().single().incomplete.assert().isEqualTo(refs.size)
            node.maintenanceStatus().assert().isEqualTo(HealthStatus.DEGRADED)
        }
    }

    @Test
    fun `a scan that loses its lease behind an incomplete snapshot should tell it, and go on where it was`(): Unit =
        runBlocking {
            var lost = true
            val losing = object : LeaseStore by leases {
                override suspend fun renew(
                    group: LeaseGroup,
                    partitions: Collection<Int>,
                    owner: String,
                    ttl: Duration,
                ): List<Lease> = if (lost) emptyList() else leases.renew(group, partitions, owner, ttl)
            }
            val n = Node("n", older, SnapshotOptions(rebuildPageSize = 1), leases = losing)
            n.maintenance.prepareWithMembership()
            val refs = listOf("a", "b").map { placed(it) }
            refs.forEach { leftIncomplete(it) }

            n.round()
            n.maintenance.leftAlone().single().incomplete.assert().isEqualTo(1)
            // However long the scan takes: none ended yet.
            time += 15.minutes
            n.maintenanceStatus().assert().isEqualTo(HealthStatus.DEGRADED)

            lost = false
            n.round()
            n.maintenance.leftAlone().single().incomplete.assert().isEqualTo(refs.size)
            n.replays.map { it.first }.assert().containsExactlyElementsOf(refs.map { it.id })
        }

    @Test
    fun `another node's seal clears leftAlone and keeps the wait, which an epoch advance ends`(): Unit = runBlocking {
        val n = Node("n", older)
        val n1 = Node("n1", newer)
        listOf(n, n1).forEach { it.maintenance.prepareWithMembership() }
        leftIncomplete(placed("a"))
        n.round()
        n.maintenance.leftAlone().single().wait.assert().isEqualTo(RebuildWaits.FIRST)
        val claimed = checkNotNull(store.memory.table(TYPE))

        n1.round()
        rebuilding().assert().isFalse()
        n.round()
        n.maintenance.leftAlone().assert().isEmpty()

        // Node N's next write sets the table rebuilding again, under the same claim: for node N+1, not for itself.
        val late = placed("b")
        leftIncomplete(late)
        checkNotNull(store.memory.table(TYPE)).let {
            (it.epoch to it.generation).assert().isEqualTo(claimed.epoch to claimed.generation)
        }
        n.round()
        n.replaysOf(late).assert().isEmpty()
        time += RebuildWaits.FIRST
        n.round()
        n.replaysOf(late).assert().hasSize(1)
        n.maintenance.leftAlone().single().wait.assert().isEqualTo(RebuildWaits.FIRST * 2)

        val current = checkNotNull(store.memory.table(TYPE))
        store.memory.replace(TYPE, current, current.renewed(current.generation + 1)).assert().isTrue()
        n.round()
        n.replaysOf(late).assert().hasSize(2)
        n.maintenance.leftAlone().single().wait.assert().isEqualTo(RebuildWaits.FIRST)
    }

    @Test
    fun `a table sealed while an older node scans it should not be left alone when the run ends`(): Unit = runBlocking {
        // Another node seals the table just after this one read its first page.
        val sealing = object : SnapshotStore by store {
            override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by store.rebuilds {
                override suspend fun pending(
                    type: AggregateType,
                    epoch: Int,
                    after: AggregateRef?,
                    limit: Int,
                ): List<PendingSnapshot> = store.rebuilds.pending(type, epoch, after, limit).also { page ->
                    if (page.isNotEmpty()) {
                        val current = checkNotNull(store.memory.table(type))
                        store.memory.replace(type, current, current.finished()).assert().isTrue()
                    }
                }
            }
        }
        val n = Node("n", older, store = sealing).also { it.maintenance.prepareWithMembership() }
        val ref = placed("a")
        leftIncomplete(ref)

        n.round()

        n.replaysOf(ref).assert().hasSize(1)
        n.maintenance.leftAlone().assert().isEmpty()
    }

    @Test
    fun `a rebuild request that finds the table renewed clears leftAlone and the wait`(): Unit = runBlocking {
        val n = Node("n", older).also { it.maintenance.prepareWithMembership() }
        val ref = placed("a")
        leftIncomplete(ref)
        n.round()
        n.maintenance.leftAlone().assert().hasSize(1)

        // The request marks the table before the node's next round, which then sees no advance itself.
        val current = checkNotNull(store.memory.table(TYPE))
        store.memory.replace(TYPE, current, current.renewed(current.generation + 1)).assert().isTrue()
        n.requestRebuild(ref)
        n.maintenance.leftAlone().assert().isEmpty()

        val replaysBefore = n.replaysOf(ref).size
        n.round()
        n.replaysOf(ref).size.assert().isEqualTo(replaysBefore + 1)
    }

    @Test
    fun `leftAlone clears on table removal and foreign claim`(): Unit = runBlocking {
        val ref = placed("a")

        val removedNode = Node("n-rem", older).also { it.maintenance.prepareWithMembership() }
        leftIncomplete(ref)
        removedNode.round()
        removedNode.maintenance.leftAlone().assert().hasSize(1)
        store.removed = true
        removedNode.round()
        removedNode.maintenance.leftAlone().assert().isEmpty()
        store.removed = false

        val foreignNode = Node("n-for", older).also { it.maintenance.prepareWithMembership() }
        leftIncomplete(placed("b"))
        foreignNode.round()
        foreignNode.maintenance.leftAlone().assert().hasSize(1)
        val current = checkNotNull(store.memory.table(TYPE))
        leases.heartbeat(
            GROUP.service,
            "n-rev2",
            "n-rev2",
            30.seconds,
            setOf(ModelMembership.groupOf(TYPE, 2, current.accessSchema)),
            "${GROUP.name}#model",
        )
        store.memory.replace(TYPE, current, current.claimed(2, current.accessSchema)).assert().isTrue()
        foreignNode.round()
        foreignNode.maintenance.leftAlone().assert().isEmpty()
    }

    @Test
    fun `leftAlone clears when the table record disappears`(): Unit = runBlocking {
        val ref = placed("a")
        var vanished = false
        val vanishingStore = object : SnapshotStore by store {
            override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by store.rebuilds {
                override suspend fun table(type: AggregateType): SnapshotTable? =
                    if (vanished) null else store.rebuilds.table(type)

                override suspend fun replace(
                    type: AggregateType,
                    before: SnapshotTable?,
                    after: SnapshotTable,
                ): Boolean {
                    if (vanished && before == null) {
                        vanished = false
                        return true
                    }
                    return store.rebuilds.replace(type, before, after)
                }
            }
        }
        val maintenance = snapshotMaintenanceWithMembership(
            TYPE.context,
            GROUP,
            "n-vanish",
            listOf(older),
            SnapshotTargets.single(vanishingStore),
            Kernel(log, codec),
            codec,
            log,
            leases,
            listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), ledger)),
            time = time,
        )
        maintenance.prepareWithMembership()
        leftIncomplete(ref)
        maintenance.maintain()
        maintenance.leftAlone().assert().hasSize(1)

        // When the table record disappears, claimLoop clears leftAlone and waits immediately.
        vanished = true
        val current = checkNotNull(store.memory.table(TYPE))
        store.memory.replace(TYPE, current, current.finished()).assert().isTrue()
        maintenance.maintain()
        maintenance.leftAlone().assert().isEmpty()
    }

    @Test
    fun `stop clears leftAlone even when lease release fails`(): Unit = runBlocking {
        val ref = placed("a")
        var failRelease = false
        val failingLeases = object : LeaseStore by leases {
            override suspend fun release(group: LeaseGroup, partition: Int, owner: String): Boolean {
                if (failRelease) throw StorageUnavailableException("lease store down during stop")
                return leases.release(group, partition, owner)
            }
        }
        val stopping = snapshotMaintenanceWithMembership(
            TYPE.context,
            GROUP,
            "n-stop",
            listOf(older),
            SnapshotTargets.single(store),
            Kernel(log, codec),
            codec,
            log,
            failingLeases,
            listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), ledger)),
            time = time,
        )
        stopping.prepareWithMembership()
        leftIncomplete(ref)
        stopping.maintain()
        stopping.leftAlone().assert().hasSize(1)

        failRelease = true
        assertThrows<StorageUnavailableException> { stopping.stopWithMembership() }
        stopping.leftAlone().assert().isEmpty()
    }

    @Test
    fun `leaveAlone log caps displayed fields to 5 names when more than 5 distinct fields are left out`(): Unit =
        runBlocking {
            val n = Node("n", older).also { it.maintenance.prepareWithMembership() }
            val ref = placed("many-fields", 0, by = older)
            val stream = log.read(ref).let { flow ->
                val list = mutableListOf<me.ahoo.wow.spi.log.EventStreamRecord>()
                flow.collect { list += it }
                list.last()
            }
            val extras = (1..8).joinToString(",") { "\"extra_$it\":$it" }
            log.append(
                stream.copyWith(
                    version = stream.version + 1,
                    commandId = "c-8",
                    requestId = "r-8",
                    events = listOf(me.ahoo.wow.spi.log.EventRecord(PLACED, 1, """{"amount":5,$extras}""")),
                ),
            )
            store.save(snapshotBy(older, ref).copyWith(epoch = 1)).written.assert().isTrue()
            leftStale(ref)

            LoggedEvents.of<SnapshotMaintenance>().use { logged ->
                n.round()
                n.maintenance.leftAlone().single().fields.assert().hasSize(8)
                logged.messages.last().assert().contains("and 3 more; see maintenance health")
            }
        }
}
