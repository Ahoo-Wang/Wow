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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.seconds

/**
 * Edge cases of [LeftOutFieldCollector] and [SnapshotMaintenance.leftAlone] cleanup: exact 128/129 cap boundary,
 * bounded log formatting, and clearing on epoch advance, table removal, deleted table record, foreign claim, and stop
 * (including when lease release fails).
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
            val n = Node("n", older).also { it.maintenance.prepare() }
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

    @Test
    fun `leftAlone clears on table removal and foreign claim`(): Unit = runBlocking {
        val ref = placed("a")

        val removedNode = Node("n-rem", older).also { it.maintenance.prepare() }
        leftIncomplete(ref)
        removedNode.round()
        removedNode.maintenance.leftAlone().assert().hasSize(1)
        store.removed = true
        removedNode.round()
        removedNode.maintenance.leftAlone().assert().isEmpty()
        store.removed = false

        val foreignNode = Node("n-for", older).also { it.maintenance.prepare() }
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
        val maintenance = SnapshotMaintenance(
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
        maintenance.prepare()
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
        val stopping = SnapshotMaintenance(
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
        stopping.prepare()
        leftIncomplete(ref)
        stopping.maintain()
        stopping.leftAlone().assert().hasSize(1)

        failRelease = true
        assertThrows<StorageUnavailableException> { stopping.stop() }
        stopping.leftAlone().assert().isEmpty()
    }

    @Test
    fun `leaveAlone log caps displayed fields to 5 names when more than 5 distinct fields are left out`(): Unit =
        runBlocking {
            val n = Node("n", older).also { it.maintenance.prepare() }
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
