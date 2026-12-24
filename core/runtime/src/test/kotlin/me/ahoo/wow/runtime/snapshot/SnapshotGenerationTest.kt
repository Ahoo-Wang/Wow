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
 * A table's generation ([SnapshotTable.generation], #7251): a claim above the record's renews the table, filled again
 * by a backfill named after the record's generation; a lowered one or a store that cannot renew leaves the record, told
 * once; and a node that first sees a generation in round n marks its table no earlier than round n + 2.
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

    /** A store whose first backfill mark comes after another node renewed the table to 3, as a race would have it. */
    private class RenewedBeforeMark(private val memory: InMemorySnapshotStore) :
        SnapshotStore by memory,
        SnapshotRebuildStore by memory {
        override val rebuilds: SnapshotRebuildStore get() = this

        private suspend fun renewedFirst(type: AggregateType) {
            memory.renew(type, RACED)
        }

        override suspend fun markBackfilled(type: AggregateType, revision: Int, generation: Int): SnapshotTable? {
            renewedFirst(type)
            return memory.markBackfilled(type, revision, generation)
        }

        override suspend fun mark(type: AggregateType, revision: Int, rebuilding: Boolean?, backfilled: Boolean?):
            SnapshotTable? {
            if (backfilled == true) renewedFirst(type)
            return memory.mark(type, revision, rebuilding, backfilled)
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

        override suspend fun claim(type: AggregateType, revision: Int, fill: SnapshotFill, lower: Boolean): SnapshotTable =
            memory.claim(type, revision, fill, lower).read()

        override suspend fun renew(type: AggregateType, generation: Int): SnapshotTable? {
            gone = false
            return memory.renew(type, generation)
        }
    }

    /** A store that renews, its records in memory, and keeps the SPI's default mark: none above generation 1. */
    private class DefaultMark(private val memory: InMemorySnapshotStore) :
        SnapshotStore by memory,
        SnapshotRebuildStore by memory {
        override val rebuilds: SnapshotRebuildStore get() = this

        override suspend fun markBackfilled(type: AggregateType, revision: Int, generation: Int): SnapshotTable? =
            super<SnapshotRebuildStore>.markBackfilled(type, revision, generation)
    }

    /** A store that keeps the default mark, whose table another node claims at revision 2 just before each mark. */
    private class ClaimedBeforeMark(private val memory: InMemorySnapshotStore) :
        SnapshotStore by memory,
        SnapshotRebuildStore by memory {
        override val rebuilds: SnapshotRebuildStore get() = this

        override suspend fun markBackfilled(type: AggregateType, revision: Int, generation: Int): SnapshotTable? {
            memory.claim(type, 2, SnapshotFill.SUBSCRIPTION)
            return super<SnapshotRebuildStore>.markBackfilled(type, revision, generation)
        }
    }

    /** A store that keeps its records in memory and cannot renew them, as the SPI's default. */
    private class Unrenewable(private val memory: InMemorySnapshotStore) :
        SnapshotStore by memory,
        SnapshotRebuildStore by memory {
        override val rebuilds: SnapshotRebuildStore get() = this

        override suspend fun renew(type: AggregateType, generation: Int): SnapshotTable? = null
    }

    private fun maintenance(node: String, generation: Int, store: SnapshotStore = memory) = SnapshotMaintenance(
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

    /** [subscription]'s checkpoint in every partition at the log's head now. */
    private suspend fun atHeads(subscription: String) {
        (0 until PARTITIONS).forEach {
            checkpoints.saveAll(CheckpointGroup.of(GROUP), listOf(Checkpoint.of(subscription, it, log.head(it) ?: 0L)))
        }
    }

    /** A table at generation 1, filled by the store's subscription and marked caught up by [node]. */
    private suspend fun caughtUp(node: SnapshotMaintenance): SnapshotTable {
        node.prepare().assert().isEmpty()
        atHeads(primary)
        node.maintain()
        node.maintain()
        return checkNotNull(memory.table(type)).also { it.backfilled.assert().isTrue() }
    }

    private suspend fun warned(level: Level = Level.WARN, block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(SnapshotMaintenance::class.java.name) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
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
            val warnings = warned { backfills = raised.prepare() }
            backfills.map { it.name }.assert().containsExactly("$primary#counter@2")
            checkNotNull(memory.table(type)).assert().isEqualTo(
                SnapshotTable.of(
                    1,
                    rebuilding = false,
                    backfilled = false,
                    fill = SnapshotFill.BACKFILL,
                    generation = 2
                ),
            )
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
            maintenance("two", 2).prepare()
            val lowered = maintenance("three", 1)
            lateinit var backfills: List<SnapshotSubscription>
            val warnings = warned {
                backfills = lowered.prepare()
                lowered.maintain()
            }
            backfills.map { it.name }.assert().containsExactly("$primary#counter@2")
            checkNotNull(memory.table(type)).generation.assert().isEqualTo(2)
            warnings.single().assert().contains(
                "wow.aggregates.[shop.counter].snapshot.generation is 1 on this node, below the generation 2",
                "the record's stands",
                "this node says so until it restarts with the raised key",
            )
        }

    @Test
    fun `a store that cannot renew leaves the record as it is, told once`(): Unit = runBlocking {
        commit("a")
        caughtUp(maintenance("one", 1))
        val raised = maintenance("two", 2, Unrenewable(memory))
        lateinit var backfills: List<SnapshotSubscription>
        val warnings = warned {
            backfills = raised.prepare()
            raised.maintain()
        }
        backfills.assert().isEmpty()
        checkNotNull(
            memory.table(type)
        ).assert().isEqualTo(SnapshotTable.of(1, rebuilding = false, fill = SnapshotFill.SUBSCRIPTION))
        warnings.single().assert().contains(
            "The store default cannot fill the snapshot table of shop.counter again (SnapshotRebuildStore.renew)",
            "snapshot.generation = 2 is not applied",
        )
    }

    @Test
    fun `a node that first sees a generation in round n marks its table no earlier than n + 2, by heads of n + 1`():
        Unit = runBlocking {
        commit("a")
        // The running node: its table at generation 1 is still catching up, so each of its rounds reads the heads.
        val running = maintenance("running", 1)
        running.prepare().assert().isEmpty()
        running.maintain()
        // Another node renews it; its backfill reaches the head at once.
        maintenance("renewing", 2).prepare()
        val backfill = "$primary#counter@2"
        atHeads(backfill)
        // Round n: the running node sees generation 2; heads read before it are not checked against.
        running.maintain()
        checkNotNull(memory.table(type)).backfilled.assert().isFalse()
        // An entry the running node might have passed over before round n, committed before its heads of n + 1.
        commit("b")
        // Round n + 1: the heads of round n are not checked against either.
        running.maintain()
        checkNotNull(memory.table(type)).backfilled.assert().isFalse()
        // Round n + 2: the heads of round n + 1 hold the later entry, which the backfill has not reached.
        running.maintain()
        checkNotNull(memory.table(type)).backfilled.assert().isFalse()
        atHeads(backfill)
        running.maintain()
        checkNotNull(memory.table(type)).assert().isEqualTo(
            SnapshotTable.of(1, rebuilding = false, backfilled = true, fill = SnapshotFill.BACKFILL, generation = 2),
        )
    }

    @Test
    fun `the renewing node counts its prepare as round 0, so marks no earlier than its second round`(): Unit =
        runBlocking {
            commit("a")
            caughtUp(maintenance("one", 1))
            val raised = maintenance("two", 2)
            raised.prepare()
            atHeads("$primary#counter@2")
            raised.maintain()
            checkNotNull(memory.table(type)).backfilled.assert().isFalse()
            raised.maintain()
            checkNotNull(memory.table(type)).backfilled.assert().isTrue()
        }

    @Test
    fun `a store that renews and keeps the default mark should be told once, its table staying rebuilding`(): Unit =
        runBlocking {
            commit("a")
            caughtUp(maintenance("one", 1))
            val raised = maintenance("two", 2, DefaultMark(memory))
            val warnings = warned {
                raised.prepare()
                atHeads("$primary#counter@2")
                repeat(ROUNDS) { raised.maintain() }
            }
            checkNotNull(memory.table(type)).backfilled.assert().isFalse()
            raised.rebuilding(type).assert().isTrue()
            warnings.filter { REFUSED in it }.single().assert().contains(
                "The snapshots of shop.counter in default caught up with the log at generation 2",
                "A store that renews overrides markBackfilled",
            )
        }

    @Test
    fun `a mark refused because the table was claimed at another revision meanwhile should not be told as refused`():
        Unit = runBlocking {
        commit("a")
        caughtUp(maintenance("one", 1))
        val raised = maintenance("two", 2, ClaimedBeforeMark(memory))
        warned {
            raised.prepare()
            atHeads("$primary#counter@2")
            repeat(ROUNDS) { raised.maintain() }
        }.none { REFUSED in it }.assert().isTrue()
        checkNotNull(memory.table(type)).revision.assert().isEqualTo(2)
    }

    @Test
    fun `a mark checked at one generation should not mark the table renewed meanwhile`(): Unit = runBlocking {
        commit("a")
        caughtUp(maintenance("one", 1))
        val raised = maintenance("two", 2, RenewedBeforeMark(memory))
        raised.prepare()
        atHeads("$primary#counter@2")
        // A renewal moved the generation: the store refused nothing, and nothing says it did.
        warned {
            raised.maintain()
            raised.maintain()
        }.none { REFUSED in it }.assert().isTrue()
        // Its backfill at 2 reached the heads, but the table was renewed to 3 before the mark: it stays not backfilled.
        checkNotNull(memory.table(type)).assert().isEqualTo(
            SnapshotTable.of(
                1,
                rebuilding = false,
                backfilled = false,
                fill = SnapshotFill.BACKFILL,
                generation = RACED
            ),
        )
        raised.rebuilding(type).assert().isTrue()
    }

    @Test
    fun `a running node that found the table removed should serve it again at its next round after a renewal`():
        Unit = runBlocking {
        commit("a")
        val store = Removable(memory)
        val running = maintenance("running", 1, store)
        running.prepare()
        atHeads(primary)
        running.maintain()
        running.maintain()
        store.gone = true
        val errors = warned(Level.ERROR) { running.maintain() }
        running.removedFrom(type).assert().isEqualTo(SnapshotTargets.DEFAULT_STORE)
        errors.single().assert().contains(
            "Raise wow.aggregates.[shop.counter].snapshot.generation above 1 and restart the nodes",
        )
        // Another node renews it; the running one, not restarted, reads the record at its next round.
        maintenance("renewing", 2, store).prepare()
        val warnings = warned { running.maintain() }
        running.removedFrom(type).assert().isNull()
        running.rebuilding(type).assert().isTrue()
        warnings.single().assert().contains("this node says so until it restarts with the raised key")
        // It marks the renewed table once the backfill of generation 2 reached heads read after it saw it.
        atHeads("$primary#counter@2")
        running.maintain()
        running.maintain()
        running.rebuilding(type).assert().isFalse()
        checkNotNull(store.table(type)).generation.assert().isEqualTo(2)
    }

    private companion object {
        /** The words of the warning that a store marked nothing at the generation checked. */
        const val REFUSED = "but the store marked nothing"
        const val ROUNDS = 6

        const val RACED = 3
        const val CONTEXT = "shop"
        val GROUP = LeaseGroup.of("service", "shop")
        const val PARTITIONS = 2
    }
}
