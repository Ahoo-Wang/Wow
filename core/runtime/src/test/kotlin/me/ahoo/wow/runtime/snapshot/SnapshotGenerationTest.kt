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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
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
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.hours

/**
 * A table's generation ([SnapshotTable.generation], #7251): a claim above the record's renews the table via whole-record
 * CAS (`replace`), filled again by a backfill named after the store and the record's generation; a lowered one leaves
 * the record, told once, as a warning unless the key is at its default (#10376); and a node that first sees a
 * generation in round n marks its table no earlier than round n + 2.
 */
class SnapshotGenerationTest {
    data class Add(val amount: Int)
    data class Added(val amount: Int)

    class Counter {
        var total = 0
    }

    private val model: AggregateModel<Counter> = aggregate<Counter>(CONTEXT, "counter") {
        initial { Counter() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added> { total += it.amount }
    }

    private val log = InMemoryEventLog(PARTITIONS)
    private val codec = EventCodec()
    private val kernel = Kernel(log, codec)
    private val leases = InMemoryLeaseStore()
    private val checkpoints = InMemoryCheckpointStore()
    private val memory = InMemorySnapshotStore()
    private val type = AggregateType(CONTEXT, "counter")
    private val primary = SnapshotTargets.single(memory).subscriptionOf(SnapshotTargets.DEFAULT_STORE)
    private val backfill = "$primary:${SnapshotTargets.DEFAULT_STORE}#counter"

    /** A store whose first backfill fill comes after another node renewed the table to 3. */
    private class RenewedBeforeMark(private val memory: InMemorySnapshotStore) :
        SnapshotStore by memory,
        SnapshotRebuildStore by memory {
        override val rebuilds: SnapshotRebuildStore get() = this

        override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean {
            if (before != null && !before.backfilled && after.backfilled) {
                val current = checkNotNull(memory.table(type))
                if (current.generation < RACED) {
                    memory.replace(type, current, current.renewed(RACED))
                }
            }
            return memory.replace(type, before, after)
        }
    }

    /** A store whose table is found removed once [gone] is set, until a renewal fills it again. */
    private class Removable(private val memory: InMemorySnapshotStore) :
        SnapshotStore by memory,
        SnapshotRebuildStore by memory {
        @Volatile
        var gone = false

        override val rebuilds: SnapshotRebuildStore get() = this

        private fun SnapshotTable.read() = if (gone) copyWith(removed = true) else this

        override suspend fun table(type: AggregateType): SnapshotTable? = memory.table(type)?.read()

        override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean {
            if (before != null && after.generation > before.generation) {
                gone = false
                val stored = checkNotNull(memory.table(type))
                return memory.replace(type, stored, after)
            }
            return memory.replace(type, before, after)
        }
    }

    private fun maintenance(node: String, generation: Int, store: SnapshotStore = memory) = snapshotMaintenanceWithMembership(
        CONTEXT,
        GROUP,
        node,
        listOf(model),
        SnapshotTargets(
            SnapshotTargets.DEFAULT_STORE,
            mapOf(SnapshotTargets.DEFAULT_STORE to store),
            fallback = SnapshotPlacement(SnapshotTargets.DEFAULT_STORE, generation = generation),
        ),
        kernel,
        codec,
        log,
        leases,
        listOf(LogProgress(GROUP, log, checkpoints, InMemoryFailureLedger())),
        SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
    )

    private suspend fun commit(id: String): AggregateRef {
        val ref = type.ref("tenant", id)
        kernel.execute(model, Command("c-$id", "r-$id", ref, Add(1)))
        return ref
    }

    private suspend fun atHeads(subscription: String) {
        (0 until PARTITIONS).forEach {
            checkpoints.saveAll(CheckpointGroup.of(GROUP), listOf(Checkpoint.of(subscription, it, log.head(it) ?: 0L)))
        }
    }

    private suspend fun caughtUp(node: SnapshotMaintenance): SnapshotTable {
        node.prepareWithMembership().assert().isEmpty()
        atHeads(primary)
        node.maintain()
        node.maintain()
        return checkNotNull(memory.table(type)).also { it.backfilled.assert().isTrue() }
    }

    private suspend fun warned(level: Level = Level.WARN, block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(SnapshotMaintenance::class.java.name) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val previous = logger.level
        logger.level = Level.INFO
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
            logger.level = previous
        }
        return appender.list.filter { it.level == level }.map { it.formattedMessage }
    }

    @Test
    fun `a claim above the record's generation renews the table, filled by a backfill of that generation`(): Unit =
        runBlocking {
            commit("a")
            caughtUp(maintenance("one", 1))
            val raised = maintenance("two", 2)
            lateinit var backfills: List<SnapshotSubscription>
            val warnings = warned { backfills = raised.prepareWithMembership() }
            backfills.map { it.name }.assert().containsExactly("$backfill@2")
            checkNotNull(memory.table(type)).let {
                it.revision.assert().isEqualTo(1)
                it.rebuilding.assert().isTrue()
                it.backfilled.assert().isFalse()
                it.fill.assert().isEqualTo(SnapshotFill.BACKFILL)
                it.generation.assert().isEqualTo(2)
            }
            raised.rebuilding(type).assert().isTrue()
            warnings.single().assert().contains(
                "is at generation 2 (wow.aggregates.[shop.counter].snapshot.generation)",
                "filled again from the log's beginning",
            )
        }

    @Test
    fun `a lowered generation leaves the record's, its backfill named after it, and is told once`(): Unit =
        runBlocking {
            commit("a")
            caughtUp(maintenance("one", 1))
            maintenance("two", 3).prepareWithMembership()
            val lowered = maintenance("three", 2)
            lateinit var backfills: List<SnapshotSubscription>
            val warnings = warned {
                backfills = lowered.prepareWithMembership()
                lowered.maintain()
            }
            backfills.map { it.name }.assert().containsExactly("$backfill@3")
            checkNotNull(memory.table(type)).generation.assert().isEqualTo(3)
            warnings.single().assert().contains(
                "wow.aggregates.[shop.counter].snapshot.generation is 2 on this node, below the generation 3",
                "the record's stands",
                "this node says so until it restarts with the raised key",
            )
        }

    @Test
    fun `a key at its default below the record's generation is told once, but warns of nothing`(): Unit = runBlocking {
        commit("a")
        caughtUp(maintenance("one", 1))
        maintenance("two", 2).prepareWithMembership()
        val standing = maintenance("three", 1)
        lateinit var told: List<String>
        warned {
            told = warned(Level.INFO) {
                standing.prepareWithMembership()
                standing.maintain()
            }
        }.assert().isEmpty()
        told.filter { "below the generation" in it }.single().assert()
            .contains("snapshot.generation is 1 on this node, below the generation 2")
    }

    @Test
    fun `a node that first sees a generation in round n marks its table no earlier than n + 2, by heads of n + 1`():
        Unit = runBlocking {
        commit("a")
        val running = maintenance("running", 1)
        running.prepareWithMembership().assert().isEmpty()
        running.maintain()
        maintenance("renewing", 2).prepareWithMembership()
        atHeads("$backfill@2")
        running.maintain()
        checkNotNull(memory.table(type)).backfilled.assert().isFalse()
        commit("b")
        running.maintain()
        checkNotNull(memory.table(type)).backfilled.assert().isFalse()
        running.maintain()
        checkNotNull(memory.table(type)).backfilled.assert().isFalse()
        atHeads(primary)
        atHeads("$backfill@2")
        running.maintain()
        checkNotNull(memory.table(type)).let {
            it.revision.assert().isEqualTo(1)
            it.rebuilding.assert().isFalse()
            it.backfilled.assert().isTrue()
            it.fill.assert().isEqualTo(SnapshotFill.BACKFILL)
            it.generation.assert().isEqualTo(2)
        }
    }

    @Test
    fun `the renewing node counts its prepare as round 0, so marks no earlier than its second round`(): Unit =
        runBlocking {
            commit("a")
            caughtUp(maintenance("one", 1))
            val raised = maintenance("two", 2)
            raised.prepareWithMembership()
            atHeads("$backfill@2")
            raised.maintain()
            checkNotNull(memory.table(type)).backfilled.assert().isFalse()
            raised.maintain()
            checkNotNull(memory.table(type)).backfilled.assert().isTrue()
        }

    @Test
    fun `a mark checked at one generation should not mark the table renewed meanwhile`(): Unit = runBlocking {
        commit("a")
        caughtUp(maintenance("one", 1))
        val raised = maintenance("two", 2, RenewedBeforeMark(memory))
        raised.prepareWithMembership()
        atHeads("$backfill@2")
        raised.maintain()
        raised.maintain()
        checkNotNull(memory.table(type)).let {
            it.revision.assert().isEqualTo(1)
            it.rebuilding.assert().isTrue()
            it.backfilled.assert().isFalse()
            it.fill.assert().isEqualTo(SnapshotFill.BACKFILL)
            it.generation.assert().isEqualTo(RACED)
        }
        raised.rebuilding(type).assert().isTrue()
    }

    @Test
    fun `a running node that found the table removed should serve it again at its next round after a renewal`():
        Unit = runBlocking {
        commit("a")
        val store = Removable(memory)
        val running = maintenance("running", 1, store)
        running.prepareWithMembership()
        atHeads(primary)
        running.maintain()
        running.maintain()
        store.gone = true
        val errors = warned(Level.ERROR) { running.maintain() }
        running.removedFrom(type).assert().isEqualTo(SnapshotTargets.DEFAULT_STORE)
        errors.single().assert().contains(
            "Raise wow.aggregates.[shop.counter].snapshot.generation above 1 and restart the nodes",
        )
        maintenance("renewing", 2, store).prepareWithMembership()
        running.maintain()
        running.removedFrom(type).assert().isNull()
        running.rebuilding(type).assert().isTrue()
        atHeads("$backfill@2")
        running.maintain()
        running.maintain()
        running.rebuilding(type).assert().isFalse()
        checkNotNull(store.table(type)).generation.assert().isEqualTo(2)
    }

    private companion object {
        const val RACED = 3
        const val CONTEXT = "shop"
        val GROUP = LeaseGroup.of("service", "shop")
        const val PARTITIONS = 2
    }
}
