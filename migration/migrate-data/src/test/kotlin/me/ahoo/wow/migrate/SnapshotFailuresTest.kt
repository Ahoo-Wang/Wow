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

package me.ahoo.wow.migrate

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #7319: a snapshot walk that cannot write some instances' snapshots completes all the same, keeping where the V10
 * log stood when it started, and records them; the next run writes them first and then catches up from there, reading
 * nothing it had written. A walk that failed used to start again from the first instance without that position, so the
 * walk after it went over every instance a third time, at the cut-over say.
 */
class SnapshotFailuresTest {
    @TempDir
    lateinit var directory: Path

    private val order = NineXAggregate("example-service", "order")
    private val cart = NineXAggregate("example-service", "cart")
    private val streams = NineXExample.streams()
    private val log = ReadsLog(InMemoryEventLog(4))
    private val checkpoints = InMemoryCheckpointRepository()
    private val printed = mutableListOf<String>()
    private val models = MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel))

    /** The log, recording the instances whose whole history is read: one a snapshot written. */
    private class ReadsLog(private val log: InMemoryEventLog) : EventLog by log {
        val reads: MutableList<String> = CopyOnWriteArrayList()

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
            reads += ref.id
            return log.read(ref, fromVersion, toVersion)
        }
    }

    private suspend fun imported(source: NineXEventSource, options: ImportOptions = ImportOptions()) {
        val importer = EventStreamImporter(source, NineXExample.plan, { log }, checkpoints, options)
        importer.importAll(order)
        importer.importAll(cart)
    }

    private fun writer(source: NineXEventSource, store: SnapshotStore? = null) = SnapshotWriter(
        source,
        NineXExample.plan,
        models,
        { log },
        { store ?: InMemorySnapshotStore() },
        checkpoints,
        ImportOptions(pageSize = 2),
        report = { printed += it },
        codec = EventCodec(),
    )

    /** The instances `later-1`..`later-[count]` of the example's order, 9.x streams the import has not read yet. */
    private fun later(count: Int): List<NineXStream> = (1..count).map { n ->
        streams.first { it.aggregate == order && it.version == 1 }
            .let { it.copy(id = "later-$n", aggregateId = it.aggregateId.copy(id = "later-$n")) }
    }

    @Test
    fun `a walk with failures completes, and the next run writes them first and reads nothing it had written`() =
        runTest {
            imported(InMemoryNineXEventSource(streams))
            val ahead = InMemoryNineXEventSource(streams + later(2))
            val walked = writer(ahead).writeAll(order)
            walked.done.assert().isTrue()
            walked.written.assert().isEqualTo(1)
            walked.failed.assert().isEqualTo(2)
            walked.failedInstances.assert().containsExactly(
                NineXAggregateId("later-1", "(0)"),
                NineXAggregateId("later-2", "(0)"),
            )
            walked.render().assert().startsWith(
                "example-service.order snapshots done: 3 instances, 1 V10 snapshots written, 0 already there, " +
                    "2 failed: (0)/later-1, (0)/later-2, ",
            )
            val heads = checkpoints.load().snapshotsOf(order)!!.also {
                it.completed.assert().isTrue()
                it.failedInstances.assert().hasSize(2)
            }.heads!!

            // The tail brings them in; the next run writes them first, each once, and reads no other instance.
            imported(ahead, ImportOptions(restart = true))
            log.reads.clear()
            writer(ahead).writeAll(order).also {
                it.caughtUp.assert().isTrue()
                it.retried.assert().isEqualTo(2)
                it.written.assert().isEqualTo(2)
                it.failed.assert().isEqualTo(0)
                it.render().assert().startsWith(
                    "example-service.order snapshots caught up: 2 instances, 2 that an earlier run could not write " +
                        "and those the V10 log changed since, 2 V10 snapshots written, 0 already there, ",
                )
            }
            log.reads.assert().containsExactlyInAnyOrder("later-1", "later-2")
            checkpoints.load().snapshotsOf(order)!!.also {
                it.failedInstances.assert().isEmpty()
                it.failed.assert().isEqualTo(0)
                it.heads.assert().isNotEqualTo(heads)
            }
        }

    @Test
    fun `a stream the tail appends to a retried instance after its snapshot is written is caught up by the next run`() =
        runTest {
            imported(InMemoryNineXEventSource(streams))
            val ahead = InMemoryNineXEventSource(streams + later(1))
            writer(ahead).writeAll(order).failedInstances.assert().containsExactly(NineXAggregateId("later-1", "(0)"))
            imported(ahead, ImportOptions(restart = true))
            // The tail appends a stream to later-1 once its snapshot is written, before anything else of the run.
            val origin = streams.first { it.aggregate == order }.aggregateId.id
            var appended: EventStreamRecord? = null
            val inner = InMemorySnapshotStore()
            val store = object : SnapshotStore by inner {
                override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome {
                    val saved = inner.save(snapshot)
                    if (snapshot.ref.id == "later-1" && appended == null) {
                        val second = log.read(AggregateRef(snapshot.ref.type, snapshot.ref.tenantId, origin), 2, 2)
                            .toList().single()
                        appended = second.copyWith(ref = snapshot.ref, commandId = "tail-c", requestId = "tail-r")
                        log.append(appended!!)
                    }
                    return saved
                }
            }
            writer(ahead, store).writeAll(order).also {
                it.caughtUp.assert().isTrue()
                it.retried.assert().isEqualTo(1)
                it.failed.assert().isEqualTo(0)
            }
            appended.assert().isNotNull()
            // The heads were read before the retried instance was written: the stream is after them, so the next run
            // writes later-1 again, at its new version.
            log.reads.clear()
            val saved = InMemorySnapshotStore()
            writer(ahead, saved).writeAll(order).written.assert().isEqualTo(1)
            log.reads.assert().containsExactly("later-1")
            saved.load(appended!!.ref)!!.version.assert().isEqualTo(2)
        }

    @Test
    fun `a walk stopped half way resumes after the last instance it went past`() = runTest {
        imported(InMemoryNineXEventSource(streams))
        // As a run stopped after its first page leaves it: past the example's order, with the heads it started from.
        val first = streams.first { it.aggregate == order }.aggregateId
        val heads = (0 until 4).associateWith { 0L }
        checkpoints.update { it.with(order, SnapshotCheckpoint(after = first, heads = heads)) }
        writer(InMemoryNineXEventSource(streams + later(2))).writeAll(order).also {
            it.done.assert().isTrue()
            it.failedInstances.assert().containsExactly(
                NineXAggregateId("later-1", "(0)"),
                NineXAggregateId("later-2", "(0)"),
            )
        }
        log.reads.assert().containsExactlyInAnyOrder("later-1", "later-2")
        checkpoints.load().snapshotsOf(order)!!.heads.assert().isEqualTo(heads)
    }

    @Test
    fun `an instance that fails every time stays recorded and named, written once a run`() = runTest {
        // A cart the import copied as 9.x stored it, whose last event the V10 model does not read.
        val source = InMemoryNineXEventSource(streams + NineXExample.cartRemoving("cart-null", "[null]"))
        imported(source)
        val failing = NineXAggregateId("cart-null", "(0)")
        writer(source).writeAll(cart).failedInstances.assert().containsExactly(failing)
        repeat(2) {
            log.reads.clear()
            writer(source).writeAll(cart).also {
                it.failed.assert().isEqualTo(1)
                it.failedInstances.assert().containsExactly(failing)
                it.render().assert().contains(", 1 failed: (0)/cart-null, ")
            }
            log.reads.assert().containsExactly("cart-null")
            checkpoints.load().snapshotsOf(cart)!!.failedInstances.assert().containsExactly(failing)
        }
        printed.filter { it.startsWith("FAILED example.cart/(0)/cart-null") }.assert().hasSize(3)
    }

    @Test
    fun `past the record, the next run walks every instance again from where the failed walk started`() = runTest {
        imported(InMemoryNineXEventSource(streams))
        // Past the record before the walk's last pages, which fail too.
        val ahead = InMemoryNineXEventSource(streams + later(SnapshotWriter.MAX_FAILED + 5))
        writer(ahead).writeAll(order).also {
            it.done.assert().isTrue()
            it.failed.assert().isEqualTo(SnapshotWriter.MAX_FAILED + 5L)
            it.failedInstances.assert().isNull()
            it.render().assert().contains(
                ", 1005 failed, more than 1000, too many to record: the next run walks every instance again, then " +
                    "catches up from where this walk started, ",
            )
        }
        val heads = checkpoints.load().snapshotsOf(order)!!.also { it.failedInstances.assert().isNull() }.heads!!
        log.reads.clear()
        writer(ahead).writeAll(order).failed.assert().isEqualTo(SnapshotWriter.MAX_FAILED + 5L)
        printed.assert().contains(
            "example-service.order: the last walk could not write the snapshots of more than 1000 instances, too " +
                "many to record, or $NUL_UNRECORDED, so every instance is walked again; the catch-up then starts " +
                "where that walk started.",
        )
        log.reads.size.assert().isEqualTo(SnapshotWriter.MAX_FAILED + 6)
        checkpoints.load().snapshotsOf(order)!!.heads.assert().isEqualTo(heads)
    }

    @Test
    fun `a catch-up past the record leaves its heads, and the next run walks every instance again`() = runTest {
        imported(InMemoryNineXEventSource(streams))
        writer(InMemoryNineXEventSource(streams)).writeAll(cart).failed.assert().isEqualTo(0)
        val walked = checkpoints.load().snapshotsOf(cart)!!.heads!!
        // Carts the log holds since, whose last event the V10 model does not read: more than the record holds.
        val unreadable = (1..SnapshotWriter.MAX_FAILED + 1).flatMap { NineXExample.cartRemoving("null-$it", "[null]") }
        val source = InMemoryNineXEventSource(streams + unreadable)
        imported(source, ImportOptions(restart = true))
        writer(source).writeAll(cart).also {
            it.caughtUp.assert().isTrue()
            it.failed.assert().isEqualTo(SnapshotWriter.MAX_FAILED + 1L)
            it.failedInstances.assert().isNull()
        }
        checkpoints.load().snapshotsOf(cart)!!.also {
            it.heads.assert().isEqualTo(walked)
            it.failedInstances.assert().isNull()
        }
        writer(source).writeAll(cart).caughtUp.assert().isFalse()
        printed.assert().contains(
            "example-service.cart: the last walk could not write the snapshots of more than 1000 instances, too " +
                "many to record, or $NUL_UNRECORDED, so every instance is walked again; the catch-up then starts " +
                "where that walk started.",
        )
    }

    @Test
    fun `a checkpoint that records no failed instances reads as none, and catches up`() = runTest {
        imported(InMemoryNineXEventSource(streams))
        val file = directory.resolve("checkpoints.json")
        // A completed walk as a checkpoint without the record of failed instances holds it.
        val tree = WowJson.mapper.valueToTree<ObjectNode>(checkpoints.load())
        tree.replace(
            "snapshots",
            WowJson.mapper.readTree(
                """{"example-service.order":{"completed":true,"heads":{"0":0,"1":0,"2":0,"3":0}}}""",
            ),
        )
        Files.writeString(file, tree.toString())
        val saved = FileCheckpointRepository(file).load()
        saved.snapshotsOf(order)!!.failedInstances.assert().isEmpty()
        checkpoints.save(saved)
        writer(InMemoryNineXEventSource(streams)).writeAll(order).caughtUp.assert().isTrue()
    }
}
