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
import me.ahoo.wow.runtime.access.AccessSchema
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.hours

/**
 * A snapshot table that missed commits while no subscription wrote it (#10376) is filled again when a node writes it
 * once more: its type was rolled back and returned, its store was replaced and came back, or a copy that lagged behind
 * became the default. Which subscription writes which table is the service's record in the checkpoints of
 * `snapshot-stores:<context>`, whose format these tests pin: an odd count, written there now; an even one, no more.
 *
 * A subscription that ran is told by its checkpoints at the log's heads: what it was to write there is passed.
 */
class SnapshotWritersTest {
    data class Add(val amount: Int)
    data class Added(val amount: Int)

    class Counter {
        var total = 0
    }

    private fun model(name: String): AggregateModel<Counter> = aggregate<Counter>(CONTEXT, name) {
        initial { Counter() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added> { total += it.amount }
    }

    private val counter = model("counter")
    private val other = model("other")
    private val type = AggregateType(CONTEXT, "counter")
    private val log = InMemoryEventLog(PARTITIONS)
    private val codec = EventCodec()
    private val kernel = Kernel(log, codec)
    private val leases = InMemoryLeaseStore()
    private val checkpoints = InMemoryCheckpointStore()
    private val ledger = InMemoryFailureLedger()
    private var stores: Map<String, SnapshotStore> = listOf("a", "b", "c").associateWith { InMemorySnapshotStore() }
    private var commits = 0

    /** A node of a release with [models], their snapshots in [own], [default] unless given, and copied to [copy]. */
    private fun node(
        name: String,
        default: String,
        own: String = default,
        copy: String? = null,
        models: List<AggregateModel<*>> = listOf(counter, other),
        generation: Int = 1,
        kept: CheckpointStore = checkpoints,
    ) = snapshotMaintenanceWithMembership(
        CONTEXT,
        GROUP,
        name,
        models,
        SnapshotTargets(default, stores, fallback = SnapshotPlacement(own, copy, generation = generation)),
        kernel,
        codec,
        log,
        leases,
        listOf(LogProgress(GROUP, log, kept, ledger)),
        SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
    )

    private suspend fun heads(): List<Long> = (0 until PARTITIONS).map { log.head(it) ?: 0L }

    /** Commits counters until every partition of the log holds a new one. */
    private suspend fun commit() {
        val before = heads()
        while (heads().zip(before).any { (now, then) -> now == then }) {
            val id = "c-${commits++}"
            kernel.execute(counter, Command("command-$id", "request-$id", type.ref("tenant", id), Add(1)))
        }
    }

    /** [subscription] handled every entry committed so far. */
    private suspend fun atHeads(subscription: String, kept: CheckpointStore = checkpoints) =
        kept.saveAll(LOG, heads().mapIndexed { partition, head -> Checkpoint.of(subscription, partition, head) })

    /** Where [subscription] stands in each partition; null where it has no checkpoint, so starts at the beginning. */
    private suspend fun positions(subscription: String): List<Long?> =
        (0 until PARTITIONS).map { checkpoints.loadCheckpoint(LOG, subscription, it)?.position }

    private suspend fun table(store: String): SnapshotTable = checkNotNull(stores.getValue(store).rebuilds.table(type))

    /** The counts recorded for the counters: by the store, and `0` for `wow.snapshot`, `1` for its own subscription. */
    private suspend fun recorded(kept: CheckpointStore = checkpoints): Map<Pair<String, Int>, Long> =
        kept.list(WRITERS).filter { it.subscription.startsWith("counter/") }
            .associate { (it.subscription.removePrefix("counter/") to it.partition) to it.position }

    /** Prepares a node to start: the counters' backfills it is to run. */
    private suspend fun SnapshotMaintenance.counterBackfills(): List<String> =
        prepareWithMembership().map { it.name }.filter { "#counter" in it }

    /** Runs [node] until its tables hold every commit so far, [subscriptions] being its stores', and stops it. */
    private suspend fun ran(node: SnapshotMaintenance, vararg subscriptions: String) {
        val backfills = node.prepareWithMembership().map { it.name }
        (subscriptions.toList() + backfills).forEach { atHeads(it) }
        repeat(2) { node.maintain() }
        node.stopWithMembership()
    }

    /** The table of [store] is at [generation], to be filled by a backfill of it, and a query of it told so. */
    private suspend fun SnapshotMaintenance.assertRefilled(store: String, before: SnapshotTable, generation: Int) {
        before.backfilled.assert().isTrue()
        table(store).assert().isEqualTo(
            before.copyWith(generation = generation, backfilled = false, fill = SnapshotFill.BACKFILL),
        )
        rebuilding(type).assert().isTrue()
    }

    @Test
    fun `a type that returns after a release without it is filled again, the other types as they were`(): Unit =
        runBlocking {
            commit()
            ran(node("new-1", "a"), SNAPSHOT)
            // The rollback: `wow.snapshot` passes the counters' entries over.
            commit()
            ran(node("old-1", "a", models = listOf(other)), SNAPSHOT)
            val before = table("a")

            val back = node("new-2", "a")
            back.counterBackfills().assert().containsExactly("wow.snapshot:a#counter@2")

            back.assertRefilled("a", before, generation = 2)
            positions("wow.snapshot:a#counter@2").assert().containsOnlyNulls()
            back.rebuilding(other.type).assert().isFalse()
        }

    @Test
    fun `a store the type returns to is filled again from the log's beginning`(): Unit = runBlocking {
        commit()
        ran(node("node-1", "a"), SNAPSHOT)
        commit()
        ran(node("node-2", "b"), SNAPSHOT)
        val before = table("a")

        val back = node("node-3", "a")
        back.counterBackfills().assert().containsExactly("wow.snapshot:a#counter@2")

        back.assertRefilled("a", before, generation = 2)
        positions("wow.snapshot:a#counter@2").assert().containsOnlyNulls()
        recorded().assert().isEqualTo(mapOf(("a" to 0) to 3L, ("b" to 0) to 2L))
    }

    @Test
    fun `a copy that lags behind as it becomes the default goes on from where it stood`(): Unit = runBlocking {
        commit()
        ran(node("node-1", "a", copy = "b"), SNAPSHOT, "wow.snapshot:b")
        val reached = positions("wow.snapshot:b")
        // `wow.snapshot` handles what the copy's subscription has not come to yet.
        commit()
        atHeads(SNAPSHOT)
        val before = table("b")

        val promoted = node("node-2", "b")
        val backfill = promoted.counterBackfills().single()

        backfill.assert().isEqualTo("wow.snapshot:b#counter@2")
        promoted.assertRefilled("b", before, generation = 2)
        positions(backfill).assert().isEqualTo(reached)
        repeat(2) { promoted.maintain() }
        table("b").backfilled.assert().isFalse()
        atHeads(backfill)
        promoted.maintain()
        promoted.rebuilding(type).assert().isFalse()
        recorded().assert().isEqualTo(mapOf(("a" to 0) to 2L, ("b" to 1) to 2L, ("b" to 0) to 1L))
    }

    @Test
    fun `a copy that parked an aggregate is filled from the log's beginning as it becomes the default`(): Unit =
        runBlocking {
            commit()
            ran(node("node-1", "a", copy = "b"), SNAPSHOT, "wow.snapshot:b")
            // Its checkpoint passed the aggregate's entries, whose snapshot only its own retry would have written.
            val copy = SubscriptionId(CONTEXT, "wow.snapshot:b")
            ParkedAggregates(ledger)
                .park(ParkedAggregate.of(copy, type.ref("tenant", "c-0"), 0, 1, "IllegalStateException", 0L))

            node("node-2", "b").counterBackfills().assert().containsExactly("wow.snapshot:b#counter@2")

            positions("wow.snapshot:b#counter@2").assert().containsOnlyNulls()
        }

    @Test
    fun `a third store is filled by a backfill of its own, not one at the second's checkpoints`(): Unit = runBlocking {
        commit()
        ran(node("node-1", "a"), SNAPSHOT)
        commit()
        ran(node("node-2", "b"), SNAPSHOT)

        val third = node("node-3", "c")
        third.counterBackfills().assert().containsExactly("wow.snapshot:c#counter")

        positions("wow.snapshot:c#counter").assert().containsOnlyNulls()
        repeat(2) { third.maintain() }
        table("c").backfilled.assert().isFalse()
    }

    @Test
    fun `two stores the type returns to in turn are each filled at a second generation of their own`(): Unit =
        runBlocking {
            listOf("a", "b", "a").forEachIndexed { index, store ->
                commit()
                ran(node("node-$index", store), SNAPSHOT)
            }
            val before = table("b")

            val again = node("node-3", "b")
            again.counterBackfills().assert().containsExactly("wow.snapshot:b#counter@2")

            again.assertRefilled("b", before, generation = 2)
            positions("wow.snapshot:b#counter@2").assert().containsOnlyNulls()
            repeat(2) { again.maintain() }
            table("b").backfilled.assert().isFalse()
        }

    @Test
    fun `a store created again is first claimed at a generation whose backfill has not run`(): Unit = runBlocking {
        commit()
        ran(node("node-1", "a"), SNAPSHOT)
        ran(node("node-2", "b"), SNAPSHOT)
        // Its database went, the log's checkpoints did not.
        stores = stores + ("b" to InMemorySnapshotStore())

        node("node-3", "b").counterBackfills().assert().containsExactly("wow.snapshot:b#counter@2")

        table("b").generation.assert().isEqualTo(2)
        positions("wow.snapshot:b#counter@2").assert().containsOnlyNulls()
    }

    @Test
    fun `a raised generation passes over one whose backfill has run`(): Unit = runBlocking {
        commit()
        ran(node("node-1", "a"), SNAPSHOT)
        atHeads("wow.snapshot:a#counter@2")

        node("node-2", "a", generation = 2).counterBackfills().assert().containsExactly("wow.snapshot:a#counter@3")

        table("a").generation.assert().isEqualTo(3)
    }

    @Test
    fun `a table is not marked backfilled by heads read while a live member lacks its type`(): Unit = runBlocking {
        commit()
        ran(node("new-1", "a"), SNAPSHOT)
        val old = node("old-1", "a", models = listOf(other))
        old.prepareWithMembership()
        val raised = node("new-2", "a", generation = 2)
        val backfill = raised.counterBackfills().single()
        raised.maintain()
        atHeads(backfill)

        raised.maintain()
        table("a").backfilled.assert().describedAs("a member without the type is live").isFalse()

        // What it passed over until it left comes after the heads read before.
        commit()
        old.stopWithMembership()
        raised.maintain()
        table("a").backfilled.assert().describedAs("the heads were read while it was live").isFalse()
        raised.maintain()
        table("a").backfilled.assert().describedAs("the backfill has entries left").isFalse()
        atHeads(SNAPSHOT)
        atHeads(backfill)
        raised.maintain()
        table("a").backfilled.assert().isTrue()
    }

    @Test
    fun `a table first claimed beside a live member without its type is left to a backfill`(): Unit =
        runBlocking {
            node("old-1", "a", models = listOf(other)).prepareWithMembership()

            // The log is empty: alone, the node would mark the table, which `wow.snapshot` writes from the beginning.
            node("new-1", "a").counterBackfills().assert().containsExactly("wow.snapshot:a#counter")

            table("a").backfilled.assert().isFalse()
            table("a").fill.assert().isEqualTo(SnapshotFill.BACKFILL)
        }

    /** What the maintenance warns of while [block] runs. */
    private suspend fun warned(block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(SnapshotMaintenance::class.java.name) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }

    @Test
    fun `a table filled again beside nodes that run already is told with their names, as they hold it back`(): Unit =
        runBlocking {
            commit()
            ran(node("new-1", "a"), SNAPSHOT)
            val old = node("old-1", "a", models = listOf(other))
            old.prepareWithMembership()

            val partial = warned { node("new-2", "a").prepareWithMembership() }.single()

            partial.assert().contains(
                "The snapshot table of shop.counter in the store a may miss commits",
                "at generation 2 by wow.snapshot:a#counter@2, from the log's beginning",
                "stays rebuilding until each of them restarted or stopped: [old-1]",
            )
        }

    @Test
    fun `a node that met the table filled writes with its backfill once it prepares again`(): Unit = runBlocking {
        // On an empty log the table is marked at once: as a start on standby leaves it, before the activation.
        val standby = node("node-1", "a")
        standby.prepareWithMembership()
        table("a").backfilled.assert().isTrue()
        commit()
        atHeads(SNAPSHOT)
        ran(node("node-2", "b"), SNAPSHOT)

        val backfill = standby.prepareWithMembership().single { it.name == "wow.snapshot:a#counter@2" }
        val ref = type.ref("tenant", "c-0")
        val stream = log.read(ref, 1, 1).toList().single()
        backfill.subscription.handle(backfill.subscription.decoder.decode(stream, null, null))

        stores.getValue("a").load(ref)?.version.assert().isEqualTo(1)
    }

    @Test
    fun `a restart under the same configuration fills nothing again`(): Unit = runBlocking {
        listOf("a", "b", "a").forEachIndexed { index, store ->
            commit()
            ran(node("node-$index", store), SNAPSHOT)
        }
        val filled = table("a")
        filled.generation.assert().isEqualTo(2)

        repeat(2) { node("again-$it", "a").counterBackfills().assert().isEmpty() }

        table("a").assert().isEqualTo(filled)
        recorded().getValue("a" to 0).assert().isEqualTo(3L)
    }

    @Test
    fun `a restart before the backfill caught up goes on with it, at the same generation`(): Unit = runBlocking {
        commit()
        ran(node("node-1", "a"), SNAPSHOT)
        commit()
        ran(node("node-2", "b"), SNAPSHOT)

        repeat(2) {
            node("node-3", "a").counterBackfills().assert().containsExactly("wow.snapshot:a#counter@2")
        }
        // Away and back once more: that backfill reads on from where it stood, so it misses nothing.
        commit()
        ran(node("node-4", "b"), SNAPSHOT)
        node("node-5", "a").counterBackfills().assert().containsExactly("wow.snapshot:a#counter@2")
    }

    /** [memory], which runs [first] once, just before a table marked backfilled is written to be filled again. */
    private class RacedRefill(private val memory: InMemorySnapshotStore = InMemorySnapshotStore()) :
        SnapshotStore by memory,
        SnapshotRebuildStore by memory {
        var first: (suspend () -> Unit)? = null

        override val rebuilds: SnapshotRebuildStore get() = this

        override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean {
            if (before != null && before.backfilled && !after.backfilled) {
                val raced = first
                first = null
                raced?.invoke()
            }
            return memory.replace(type, before, after)
        }
    }

    @Test
    fun `nodes that return together fill the table again once, each running its backfill`(): Unit = runBlocking {
        val raced = RacedRefill()
        stores = stores + ("a" to raced)
        commit()
        ran(node("node-1", "a"), SNAPSHOT)
        commit()
        ran(node("node-2", "b"), SNAPSHOT)
        var together: List<String> = emptyList()
        raced.first = { together = node("node-3", "a").counterBackfills() }

        val backfills = node("node-4", "a").counterBackfills()

        together.assert().containsExactly("wow.snapshot:a#counter@2")
        backfills.assert().isEqualTo(together)
        table("a").generation.assert().isEqualTo(2)
        recorded().getValue("a" to 0).assert().isEqualTo(3L)
    }

    /** [memory], which runs [first] once, just before a node's record of the snapshot stores is written. */
    private class RacedRecord(private val memory: InMemoryCheckpointStore) : CheckpointStore by memory {
        var first: (suspend () -> Unit)? = null

        private suspend fun race(group: CheckpointGroup) {
            if (group != WRITERS) return
            val raced = first
            first = null
            raced?.invoke()
        }

        override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> {
            race(group)
            return memory.begin(group, checkpoints)
        }

        override suspend fun saveAll(group: CheckpointGroup, checkpoints: List<Checkpoint>) {
            race(group)
            memory.saveAll(group, checkpoints)
        }
    }

    @Test
    fun `a node without the type that starts beside one that returns leaves the table recorded as not written`(): Unit =
        runBlocking {
            commit()
            ran(node("new-1", "a"), SNAPSHOT)
            commit()
            ran(node("old-1", "a", models = listOf(other)), SNAPSHOT)
            recorded().getValue("a" to 0).assert().isEqualTo(2L)
            val raced = RacedRecord(checkpoints)
            raced.first = { node("old-2", "a", models = listOf(other)).prepareWithMembership() }

            node("new-2", "a", kept = raced).counterBackfills().assert().containsExactly("wow.snapshot:a#counter@2")

            recorded().getValue("a" to 0).assert().isEqualTo(4L)
        }

    @Test
    fun `a service that recorded nothing yet adopts the tables it has as they are`(): Unit = runBlocking {
        commit()
        ran(node("node-1", "a"), SNAPSHOT)
        // As a release before the record left them: the tables, and the subscription's checkpoints.
        val earlier = InMemoryCheckpointStore()
        atHeads(SNAPSHOT, earlier)
        val filled = table("a")

        node("node-2", "a", kept = earlier).counterBackfills().assert().isEmpty()

        table("a").assert().isEqualTo(filled)
        recorded(earlier).assert().isEqualTo(mapOf(("a" to 0) to 1L))
    }

    /** The counters' table of [store] as `migrate-data snapshot` claims it before any node started (#11482). */
    private suspend fun claimedByMigration(store: String): SnapshotTable {
        val claimed = SnapshotTable.of(
            revision = counter.stateRevision,
            accessSchema = AccessSchema.of(counter),
            epoch = 1,
            rebuilding = true,
            backfilled = false,
            fill = SnapshotFill.SUBSCRIPTION,
        )
        val rebuilds = stores.getValue(store).rebuilds
        rebuilds.prepare(type)
        rebuilds.replace(type, null, claimed).assert().isTrue()
        return claimed
    }

    @Test
    fun `the first nodes adopt a table migrate-data claimed, left to their subscription (#11482)`(): Unit =
        runBlocking {
            commit()
            val claimed = claimedByMigration("a")

            val first = node("node-1", "a")
            first.counterBackfills().assert().isEmpty()
            // One that starts once the subscription moved on fills nothing again either.
            atHeads(SNAPSHOT)
            node("node-2", "a").counterBackfills().assert().isEmpty()

            table("a").assert().isEqualTo(claimed)
            repeat(2) { first.maintain() }
            table("a").assert().isEqualTo(claimed.filled().finished())
        }

    @Test
    fun `a table migrate-data claimed is left to a backfill beside a live member without its writer (#11482)`(): Unit =
        runBlocking {
            commit()
            val claimed = claimedByMigration("a")
            // On standby it recorded no writer yet; once activated, its `wow.snapshot` passes the counters over.
            node("old-1", "a", models = listOf(other)).prepareWithMembership(standby = true)

            val logger = LoggerFactory.getLogger(SnapshotMaintenance::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                node("new-1", "a").counterBackfills().assert().containsExactly("wow.snapshot:a#counter@2")
            } finally {
                logger.detachAppender(appender)
            }

            table("a").assert().isEqualTo(claimed.copyWith(generation = 2, fill = SnapshotFill.BACKFILL))
            recorded().assert().isEqualTo(mapOf(("a" to 0) to 1L))
            appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }.single().assert()
                .contains("another live node of the context does not write it")
                .doesNotContain("last ran without the type")
        }

    @Test
    fun `a table migrate-data claimed for a service that runs without its type is backfilled (#11482)`(): Unit =
        runBlocking {
            commit()
            // `wow.snapshot` passed the counters over.
            ran(node("node-1", "a", models = listOf(other)), SNAPSHOT)
            val claimed = claimedByMigration("a")

            node("node-2", "a").counterBackfills().assert().containsExactly("wow.snapshot:a#counter@2")

            table("a").assert().isEqualTo(claimed.copyWith(generation = 2, fill = SnapshotFill.BACKFILL))
        }

    @Test
    fun `configurations that adopt at once leave the later one's stores alone recorded as written`(): Unit =
        runBlocking {
            commit()
            val raced = RacedRecord(checkpoints)
            raced.first = { node("node-1", "b").prepareWithMembership() }

            node("node-2", "a", kept = raced).prepareWithMembership()

            recorded().assert().isEqualTo(mapOf(("a" to 0) to 1L, ("b" to 0) to 2L))
        }

    @Test
    fun `a former default store that keeps the type answers rebuilding until its own subscription catches up`(): Unit =
        runBlocking {
            commit()
            ran(node("node-1", "a"), SNAPSHOT)
            val filled = table("a")

            val changed = node("node-2", "b", own = "a")
            changed.counterBackfills().assert().isEmpty()

            table("a").assert().isEqualTo(filled.copyWith(backfilled = false, fill = SnapshotFill.SUBSCRIPTION))
            changed.rebuilding(type).assert().isTrue()
            recorded().assert().isEqualTo(mapOf(("a" to 0) to 2L, ("a" to 1) to 1L))

            atHeads("wow.snapshot:a")
            repeat(2) { changed.maintain() }
            table("a").backfilled.assert().isTrue()
            changed.rebuilding(type).assert().isFalse()
        }

    @Test
    fun `a table removed under its record waits for its generation to be raised, whichever store it is in`(): Unit =
        runBlocking {
            commit()
            ran(node("node-1", "a"), SNAPSHOT)
            commit()
            ran(node("node-2", "b"), SNAPSHOT)
            val removed = table("a").copyWith(removed = true)
            stores.getValue("a").rebuilds.replace(type, table("a"), removed).assert().isTrue()

            val back = node("node-3", "a")
            back.counterBackfills().assert().isEmpty()

            table("a").assert().isEqualTo(removed)
            back.removedFrom(type).assert().isEqualTo("a")
        }

    private companion object {
        const val CONTEXT = "shop"
        const val SNAPSHOT = "wow.snapshot"
        const val PARTITIONS = 2
        val GROUP = LeaseGroup.of("service", "shop")

        /** The context's log group, whose subscriptions' checkpoints are positions in the log. */
        val LOG: CheckpointGroup = CheckpointGroup.of(GROUP)

        /** The group of the record, as it is stored. */
        val WRITERS: CheckpointGroup = CheckpointGroup.of(LeaseGroup.of("service", "snapshot-stores:shop"))
    }
}
