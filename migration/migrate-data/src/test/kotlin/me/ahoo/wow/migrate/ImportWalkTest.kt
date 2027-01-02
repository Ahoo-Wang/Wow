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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.runtime.access.AccessSchema
import me.ahoo.wow.runtime.access.AccessStampOptions
import me.ahoo.wow.runtime.access.AccessWalking
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalk.Companion.IMPORTING
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.TestTimeSource

/**
 * An import into a service whose nodes run: it claims each type's walk once its first streams are in, so a node that
 * saw the type's store created never records them walked, and the nodes walk them unless the snapshot step completes
 * the walk.
 */
class ImportWalkTest {
    private val type = NineXExample.orderModel.type
    private val order = NineXAggregate("example-service", "order")
    private val schema = AccessSchema.of(NineXExample.orderModel)

    /** A V10 service's log, the 9.x order imported into it, and the access walks of its nodes. */
    private inner class Service {
        val log = InMemoryEventLog(4)
        val events = InMemoryNineXEventSource(NineXExample.streams())
        val checkpoints = InMemoryCheckpointRepository()
        val walked = CopyOnWriteArrayList<ObservedEvent.AccessWalked>()
        val walkTime = TestTimeSource()

        suspend fun imported(checkpoints: InMemoryCheckpointRepository = this.checkpoints) {
            EventStreamImporter(events, NineXExample.plan, { log }, checkpoints).importAll(order)
        }

        /** The snapshot step: the order's snapshots written, its history stamped, and its walk recorded. */
        suspend fun snapshots() {
            val writer = SnapshotWriter(
                events,
                NineXExample.plan,
                MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel)),
                { log },
                { InMemorySnapshotStore() },
                checkpoints,
                codec = EventCodec(),
            )
            writer.recordWalks(listOf(writer.writeAll(order)))
        }

        /** The access walks of a node of the order's context, as it starts or is activated from standby. */
        suspend fun node(): AccessWalking {
            val group = LeaseGroup.of("service", type.context)
            val leases = InMemoryLeaseStore()
            val membership = ModelMembership(
                group,
                "n-1",
                listOf(NineXExample.orderModel),
                leases,
                AccessStampOptions().memberTtl,
                time = walkTime,
            )
            membership.heartbeat()
            return AccessWalking(
                type.context,
                group,
                "n-1",
                listOf(NineXExample.orderModel),
                Kernel(log),
                { log },
                leases,
                membership,
                observer = object : Observer {
                    override fun observed(event: ObservedEvent) {
                        if (event is ObservedEvent.AccessWalked) walked += event
                    }
                },
                time = walkTime,
            ).also { it.serve() }
        }

        /** Whether each of the order's streams carries attributes. */
        suspend fun stamped(): List<Boolean> =
            log.accessWalks.aggregates(
                type,
                null,
                10
            ).refs.flatMap { ref -> log.read(ref).toList().map { it.access != null } }
    }

    @Test
    fun `the walk an import's creation of a served store records is the import's, which the node walks`(): Unit =
        runBlocking {
            val service = Service()
            val walking = service.node()
            walking.maintain()
            // The node serves the log, so the import's first append records the walk completed for its schema: the
            // import claims it in that one's place, its streams carrying no attributes.
            service.imported()
            service.log.accessWalks.walk(type).assert().isEqualTo(AccessWalk(IMPORTING, epoch = 2, heads = emptyMap()))
            service.stamped().assert().isNotEmpty().containsOnly(false)
            // The run after the first is not due; the third claims the walk in the import's place and walks it.
            walking.maintain()
            walking.maintain()
            service.log.accessWalks.walk(type)!!.let {
                it.schema.assert().isEqualTo(schema)
                it.walked.assert().isEqualTo(1)
                it.completed.assert().isTrue()
            }
            service.stamped().assert().containsOnly(true)
        }

    @Test
    fun `the import's unfinished walk is walked by a node at activation, and one the snapshot step completed is not`(): Unit =
        runBlocking {
            val walked = Service()
            walked.imported()
            walked.node().maintain().assert().isFalse()
            walked.log.accessWalks.walk(type)!!.let {
                it.schema.assert().isEqualTo(schema)
                it.walked.assert().isEqualTo(1)
                it.completed.assert().isTrue()
            }
            walked.walked.assert().isNotEmpty()
            walked.stamped().assert().containsOnly(true)

            val snapshotted = Service()
            snapshotted.imported()
            snapshotted.snapshots()
            snapshotted.log.accessWalks.walk(type).assert()
                .isEqualTo(AccessWalk(schema, epoch = 2, heads = emptyMap(), walked = 1, completed = true))
            snapshotted.node().maintain().assert().isFalse()
            snapshotted.walked.assert().isEmpty()
            snapshotted.stamped().assert().containsOnly(true)
        }

    @Test
    fun `an import replaces a recorded walk that stamped nothing, and leaves one that stamped aggregates as it is`(): Unit =
        runBlocking {
            val service = Service()
            service.imported()
            // A walk completed with nothing stamped, as a store's creation records it: an import takes its place.
            val first = checkNotNull(service.log.accessWalks.walk(type))
            val created = first.claimed(schema, emptyMap(), completed = true)
            service.log.accessWalks.replace(type, first, created).assert().isTrue()
            service.imported(InMemoryCheckpointRepository())
            val reclaimed = created.claimed(IMPORTING, emptyMap())
            service.log.accessWalks.walk(type).assert().isEqualTo(reclaimed)
            // The import's own walk, not completed, stays as it is when an import from its start appends again.
            service.imported(InMemoryCheckpointRepository())
            service.log.accessWalks.walk(type).assert().isEqualTo(reclaimed)
            // One that stamped aggregates stays: an import from its start appends the same streams again.
            val walked = reclaimed.claimed(schema, emptyMap(), completed = true).copy(walked = 1)
            service.log.accessWalks.replace(type, reclaimed, walked).assert().isTrue()
            service.imported(InMemoryCheckpointRepository())
            service.log.accessWalks.walk(type).assert().isEqualTo(walked)
        }

    @Test
    fun `streams the tail alone imports claim the type's walk, as the full import's do`(): Unit = runBlocking {
        // A type 9.x had no streams of at the full import, written during the dual run, reaches V10 through the tail
        // alone: the walk its store's creation recorded stamped nothing, and the nodes must walk what the tail appends.
        val service = Service()
        val walking = service.node()
        walking.maintain()
        val written = InMemoryNineXEventSource()
        val importer = EventStreamImporter(written, NineXExample.plan, { service.log }, service.checkpoints)
        importer.importAll(order)
        val now = System.currentTimeMillis()
        NineXExample.streams().filter { it.aggregate == order }.forEach { written.add(it.copy(createTime = now)) }

        importer.tailOnce(order)
        service.stamped().assert().describedAs("the tail imported the order").isNotEmpty()

        // As the full import's streams are: the node's runs, the first past the type's absence due, walk them.
        repeat(3) { walking.maintain() }
        service.stamped().assert().describedAs("the order's streams after the node's walks").containsOnly(true)
    }

    @Test
    fun `an import into a log that holds no store of the type claims no walk`(): Unit = runBlocking {
        val service = Service()
        // A log that says it holds none: a type it holds no store of has no walk, and claims none.
        val holdsNone = object : EventLog by service.log {
            override val accessWalks: AccessWalks = object : AccessWalks by service.log.accessWalks {
                override suspend fun holds(type: AggregateType): Boolean = false
            }
        }
        EventStreamImporter(service.events, NineXExample.plan, { holdsNone }, service.checkpoints).importAll(order)
        service.stamped().assert().isNotEmpty()
        service.log.accessWalks.walk(type).assert().isNull()
    }

    @Test
    fun `an import whose log cannot take the type fails with the refusal, and claims no walk`(): Unit = runBlocking {
        val service = Service()
        // #7622: the type's store is there but refused as it stands: each stream is answered Unwritable. The import
        // fails before it claims the walk.
        val refusal = IllegalStateException("The collection does not exist.")
        val refusing = object : EventLog by service.log {
            override val accessWalks: AccessWalks = object : AccessWalks by service.log.accessWalks {
                override suspend fun holds(type: AggregateType): Boolean = true
            }

            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                AppendOutcome.Unwritable.of(refusal)

            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
                streams.map { AppendOutcome.Unwritable.of(refusal) }
        }
        val importer = EventStreamImporter(service.events, NineXExample.plan, { refusing }, service.checkpoints)
        // The refusal itself, or its copy under coroutine stack-trace recovery.
        assertThrows<IllegalStateException> { runBlocking { importer.importAll(order) } }.message
            .assert().isEqualTo(refusal.message)
        service.log.accessWalks.walk(type).assert().isNull()
    }

    @Test
    fun `a group cut short by a store that could not be reached goes on, what it committed counted`(): Unit = runBlocking {
        val expected = Service()
        val streams = EventStreamImporter(expected.events, NineXExample.plan, { expected.log }, expected.checkpoints)
            .importAll(order).imported
        val service = Service()
        var cut = 0
        val losing = object : EventLog by service.log {
            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                if (cut > 0 || streams.size < 2) return service.log.appendAll(streams)
                val sent = streams.size / 2
                cut = streams.size - sent
                val down = AppendOutcome.Unwritable.of(StorageUnavailableException("The store was not reached."))
                return service.log.appendAll(streams.take(sent)) + List(cut) { down }
            }
        }
        val progress = EventStreamImporter(service.events, NineXExample.plan, { losing }, service.checkpoints)
            .importAll(order)
        cut.assert().describedAs("streams of a group not sent").isPositive()
        progress.imported.assert().isEqualTo(streams)
        progress.skipped.assert().isZero()
        service.stamped().size.assert().isEqualTo(expected.stamped().size)
        service.log.accessWalks.walk(type).assert().isEqualTo(AccessWalk.first(IMPORTING, emptyMap()))
    }
}
