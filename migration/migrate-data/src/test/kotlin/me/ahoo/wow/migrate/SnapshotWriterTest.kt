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
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.migrate.example.CartItemAdded
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.runtime.access.AccessSchema
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalk.Companion.IMPORTING
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventLog
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

class SnapshotWriterTest {
    private val order = NineXAggregate("example-service", "order")
    private val cart = NineXAggregate("example-service", "cart")
    private val streams = NineXExample.streams()
    private val events = InMemoryNineXEventSource(streams)
    private val log = InMemoryEventLog(4)
    private val store = InMemorySnapshotStore()
    private val checkpoints = InMemoryCheckpointRepository()
    private val reports = mutableListOf<SnapshotProgress>()
    private val printed = mutableListOf<String>()
    private val models = MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel))

    private suspend fun imported(source: NineXEventSource = events, plan: MigrationPlan = NineXExample.plan) {
        val importer = EventStreamImporter(source, plan, { log }, checkpoints)
        importer.importAll(order)
        importer.importAll(cart)
    }

    private fun writer(
        source: NineXEventSource = events,
        options: ImportOptions = ImportOptions(),
        plan: MigrationPlan = NineXExample.plan,
    ) = SnapshotWriter(
        source,
        plan,
        models,
        { log },
        { store },
        checkpoints,
        options,
        { reports += it },
        report = { printed += it },
        codec = EventCodec(),
    )

    @Test
    fun `the snapshot of each imported instance holds its V10 state at the last version`() = runTest {
        imported()
        writer(options = ImportOptions(pageSize = 1)).also {
            it.writeAll(order).written.assert().isEqualTo(1)
            it.writeAll(cart).written.assert().isEqualTo(1)
        }
        val id = streams.first { it.aggregate == order }.aggregateId
        val snapshot = store.load(NineXExample.orderModel.type.ref(id.tenantId, id.id))!!
        snapshot.version.assert().isEqualTo(4)
        snapshot.stateRevision.assert().isEqualTo(NineXExample.orderModel.stateRevision)
        snapshot.schemaFingerprint.assert().isEqualTo(EventCodec().stateSchemaFingerprint(NineXExample.orderModel))
        snapshot.scope.ownerId.assert().isEqualTo("customer-1")
        snapshot.firstEventTime.assert().isEqualTo(1792004186903)
        snapshot.lastEventTime.assert().isEqualTo(1792004186976)
        // Of the log's last stream, by which the kernel goes on from it.
        snapshot.appendId.assert().isEqualTo(log.read(snapshot.ref, 4, 4).toList().single().appendId)
        snapshot.firstOperator.assert().isEqualTo(Operator("user-1", "(0)"))
        snapshot.operator.assert().isNull()
        NineXExample.sameJson(
            WowJson.mapper.readTree(snapshot.state),
            WowJson.mapper.readTree(NineXExample.resource("order-state.json")),
        ).assert().isTrue()
        reports.last().render().assert()
            .startsWith("example-service.cart snapshots done: 1 instances, 1 V10 snapshots written, 0 already there, ")
            .contains("instances/s in ")
            .contains("; worker time: read 9.x ids ")
            .contains("read log ")
            .contains("replay ")
            .contains("save snapshot ")
            .contains("stamp ")
            .contains("checkpoints ")
        checkpoints.load().snapshotsOf(cart)!!.completed.assert().isTrue()
    }

    /** A V10 release whose class has the field then computes the state from the log instead of going on from this one. */
    @Test
    fun `the snapshot of a history holding a field the model does not know says so`() = runTest {
        val source = InMemoryNineXEventSource(
            streams.map { stream ->
                if (stream.aggregate != cart || stream.version > 1) return@map stream
                val added = stream.events.single()
                val body = (added.body as ObjectNode).deepCopy().put("coupon", "C-1")
                stream.copy(events = listOf(added.copy(body = body)))
            },
        )
        imported(source)
        writer(source).writeAll(cart).written.assert().isEqualTo(1)
        val id = streams.first { it.aggregate == cart }.aggregateId
        store.load(NineXExample.cartModel.type.ref(id.tenantId, id.id))!!.schemaFingerprint.assert().isEqualTo(
            EventCodec().stateSchemaFingerprint(NineXExample.cartModel) +
                " without CartItemAdded:${CartItemAdded::class.java.name}.coupon",
        )
    }

    @Test
    fun `writing incomplete snapshots reports a WARNING with incomplete count, field names, and consequence`() =
        runTest {
            val extra = NineXExample.cartAs("cart-2", ownerId = "customer-2")
            val source = InMemoryNineXEventSource(
                (streams + extra).map { stream ->
                    if (stream.aggregate != cart || stream.version > 1) return@map stream
                    val added = stream.events.single()
                    val body = (added.body as ObjectNode).deepCopy().put("coupon", "C-1")
                    stream.copy(events = listOf(added.copy(body = body)))
                },
            )
            imported(source)
            writer(source).writeAll(cart).written.assert().isEqualTo(2)

            val warnings = printed.filter { it.startsWith("WARNING ") }
            warnings.assert().hasSize(1)
            warnings.single().assert()
                .contains("example-service.cart", "2", "CartItemAdded:${CartItemAdded::class.java.name}.coupon")
                .contains("rebuilding", "@JsonIgnoreProperties")
                .doesNotContain("@Access")
                .containsOnlyOnce("CartItemAdded:${CartItemAdded::class.java.name}.coupon")
            reports.last().incomplete.assert().isEqualTo(2)
        }

    @Test
    fun `an @Upgrade leftover field writes a complete snapshot with no incomplete warning`() = runTest {
        val source = InMemoryNineXEventSource(
            streams.map { stream ->
                if (stream.aggregate != order || stream.version > 1) return@map stream
                val created = stream.events.single()
                val body = (created.body as ObjectNode).deepCopy().put("channel", "app")
                stream.copy(events = listOf(created.copy(body = body)))
            },
        )
        imported(source)
        val done = writer(source).writeAll(order)
        done.written.assert().isEqualTo(1)
        done.incomplete.assert().isEqualTo(0)
        printed.filter { it.startsWith("WARNING ") }.assert().isEmpty()
        val id = streams.first { it.aggregate == order }.aggregateId
        store.load(NineXExample.orderModel.type.ref(id.tenantId, id.id))!!.incomplete.assert().isFalse()
    }

    @Test
    fun `a second snapshot run warns when pending snapshots from an earlier run remain on a type without access`() =
        runTest {
            val source = InMemoryNineXEventSource(
                streams.map { stream ->
                    if (stream.aggregate != cart || stream.version > 1) return@map stream
                    val added = stream.events.single()
                    val body = (added.body as ObjectNode).deepCopy().put("coupon", "C-1")
                    stream.copy(events = listOf(added.copy(body = body)))
                },
            )
            imported(source)
            writer(source).also { first ->
                first.recordWalks(listOf(first.writeAll(order), first.writeAll(cart)))
            }
            printed.clear()

            writer(source).also { second ->
                val done = listOf(second.writeAll(order), second.writeAll(cart))
                done.sumOf { it.incomplete }.assert().isEqualTo(0)
                second.recordWalks(done)
            }
            val warnings = printed.filter { it.startsWith("WARNING ") }
            warnings.assert().hasSize(1)
            warnings.single().assert()
                .contains(NineXExample.cartModel.type.toString(), "pending", "rebuilding")
                .doesNotContain("@Access")
        }

    @Test
    fun `a catch-up warns of the incomplete snapshots it writes`() = runTest {
        imported()
        writer().writeAll(cart).incomplete.assert().isEqualTo(0)
        printed.assert().isEmpty()

        val added = streams.first { it.aggregate == cart }
        val late = added.copy(
            id = "late",
            version = streams.last { it.aggregate == cart }.version + 1,
            commandId = "late",
            requestId = "late",
            createTime = System.currentTimeMillis(),
            events = added.events.map { it.copy(body = (it.body as ObjectNode).deepCopy().put("coupon", "C-1")) },
        )
        val source = InMemoryNineXEventSource(streams + late)
        EventStreamImporter(source, NineXExample.plan, { log }, checkpoints).tailOnce(cart)

        writer(source).writeAll(cart).also {
            it.caughtUp.assert().isTrue()
            it.incomplete.assert().isEqualTo(1)
        }
        printed.single().assert().startsWith("WARNING example-service.cart: 1 V10 snapshots of example.cart ")
            .contains("CartItemAdded:${CartItemAdded::class.java.name}.coupon")
    }

    @Test
    fun `a walk that stops half-way warns of what it wrote, and the next of the rest`() = runTest {
        val carts = (NineXExample.cartAs("cart-a") + NineXExample.cartAs("cart-b")).map { stream ->
            if (stream.version > 1) return@map stream
            val added = stream.events.single()
            stream.copy(
                events = listOf(added.copy(body = (added.body as ObjectNode).deepCopy().put("coupon", "C-1"))),
            )
        }
        val source = InMemoryNineXEventSource(carts)
        EventStreamImporter(source, NineXExample.plan, { log }, checkpoints).importAll(cart)
        val stopping = SnapshotWriter(
            source,
            NineXExample.plan,
            models,
            { log },
            { store },
            checkpoints,
            ImportOptions(pageSize = 1),
            report = { printed += it },
            running = { false },
            codec = EventCodec(),
        )

        assertThrows<RunStopped> { stopping.writeAll(cart) }
        printed.single().assert().startsWith("WARNING example-service.cart: 1 V10 snapshots of example.cart ")

        printed.clear()
        writer(source).writeAll(cart).also {
            it.written.assert().isEqualTo(2)
            it.incomplete.assert().isEqualTo(1)
        }
        printed.single().assert().startsWith("WARNING example-service.cart: 1 V10 snapshots of example.cart ")
    }

    @Test
    fun `each instance's history is stamped with its state's attributes as of its last version, a later stamp kept`() =
        runTest {
            imported()
            val id = streams.first { it.aggregate == order }.aggregateId
            val ref = NineXExample.orderModel.type.ref(id.tenantId, id.id)
            // A node stamped the first stream as of a later version.
            val later = AccessValues.ofStream(emptyMap(), Scope("someone"))
            log.accessWalks.stamp(
                AccessStamp(ref, later, asOf = 9, epoch = 0, from = 1, until = 2)
            ).assert().isEqualTo(1)
            writer().writeAll(order)
            val snapshot = store.load(ref)!!
            val current = AccessValues.ofStream(emptyMap(), snapshot.scope)
            log.read(ref).toList().map { Triple(it.access, it.accessVersion, it.accessEpoch) }.assert().containsExactly(
                Triple(later, 9, 0),
                Triple(current, 4, 2),
                Triple(current, 4, 2),
                Triple(current, 4, 2),
            )
            // A catch-up stamps the instances the log changed since, as of their new last version.
            val last = streams.last { it.aggregate == order }
            val late = last.copy(
                id = "late",
                version = last.version + 1,
                commandId = "late",
                requestId = "late",
                createTime = System.currentTimeMillis(),
            )
            val source = InMemoryNineXEventSource(streams + late)
            EventStreamImporter(source, NineXExample.plan, { log }, checkpoints).tailOnce(order)
            writer(source).writeAll(order).caughtUp.assert().isTrue()
            log.read(ref).toList().map { it.accessVersion }.assert().containsExactly(9, 5, 5, 5, 5)
        }

    @Test
    fun `a type whose every 9x aggregate's snapshots completed without a failure has its walk recorded`() = runTest {
        imported()
        val orderType = NineXExample.orderModel.type
        val cartType = NineXExample.cartModel.type
        // The import claimed each type's walk once its first streams were in.
        log.accessWalks.walk(orderType).assert().isEqualTo(AccessWalk.first(IMPORTING, emptyMap()))
        val writer = writer()
        val done = listOf(writer.writeAll(order), writer.writeAll(cart))
        // A cart that failed, or is missing, records nothing of its type: the import's walk stays, for the nodes.
        writer.recordWalks(listOf(done[0], done[1].copy(failed = 1)))
        log.accessWalks.walk(orderType).assert().isEqualTo(
            AccessWalk(
                AccessSchema.of(NineXExample.orderModel),
                epoch = 2,
                heads = emptyMap(),
                walked = 1,
                completed = true,
            ),
        )
        log.accessWalks.walk(cartType)!!.schema.assert().isEqualTo(IMPORTING)
        writer.recordWalks(listOf(done[0]))
        log.accessWalks.walk(cartType)!!.schema.assert().isEqualTo(IMPORTING)
        printed.assert().containsExactly(
            "$orderType: its access walk is recorded as completed for the schema []: 1 instances stamped.",
        )
        // A walk recorded is left as it is, and one of another schema is reported.
        val cartWalk = checkNotNull(log.accessWalks.walk(cartType))
        log.accessWalks.replace(cartType, cartWalk, cartWalk.claimed("region:string", emptyMap())).assert().isTrue()
        writer.recordWalks(done)
        log.accessWalks.walk(cartType)!!.schema.assert().isEqualTo("region:string")
        printed.assert().hasSize(2)
        printed.last().assert().isEqualTo(
            "$cartType: the log records its access walk for the schema [region:string], not this model's []: it " +
                "is left as it is, and the V10 nodes of this model walk the type again.",
        )
    }

    @Test
    fun `writing snapshots while another access schema owns the walk stamps at epoch 0`() = runTest {
        imported()
        val cartType = NineXExample.cartModel.type
        val importing = checkNotNull(log.accessWalks.walk(cartType))
        log.accessWalks.replace(cartType, importing, importing.claimed("region:string", emptyMap())).assert().isTrue()
        writer().writeAll(cart).written.assert().isEqualTo(1)
        val cartId = streams.first { it.aggregate == cart }.aggregateId
        val cartRef = cartType.ref(cartId.tenantId, cartId.id)
        log.read(cartRef).toList().forEach { it.accessEpoch.assert().isEqualTo(0) }
    }

    @Test
    fun `a log that keeps no attributes is not stamped, and one that holds nothing of a type or records no claim has no walk`() =
        runTest {
            imported()
            // A log of an earlier backend, without stamps or walks: the snapshots alone.
            val plain = object : EventLog by log {
                override val accessWalks: AccessWalks? get() = null
            }
            val writer = SnapshotWriter(
                events,
                NineXExample.plan,
                models,
                { plain },
                { store },
                checkpoints,
                codec = EventCodec()
            )
            val done = listOf(writer.writeAll(order), writer.writeAll(cart))
            done.map { it.written }.assert().containsExactly(1, 1)
            writer.recordWalks(done)
            log.accessWalks.walk(NineXExample.orderModel.type)!!.schema.assert().isEqualTo(IMPORTING)
            // A log that holds none of the types: nothing to record.
            val empty = InMemoryEventLog(4)
            SnapshotWriter(events, NineXExample.plan, models, {
                empty
            }, { store }, checkpoints, codec = EventCodec()).recordWalks(done)
            empty.accessWalks.walk(NineXExample.orderModel.type).assert().isNull()
            // A claim the log does not record, and no walk recorded either: nothing to report.
            val refusing = object : EventLog by log {
                override val accessWalks: AccessWalks = object : AccessWalks by log.accessWalks {
                    override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk) = false
                }
            }
            SnapshotWriter(
                events,
                NineXExample.plan,
                models,
                { refusing },
                { store },
                checkpoints,
                report = { printed += it },
                codec = EventCodec(),
            )
                .recordWalks(done)
            printed.assert().isEmpty()
        }

    @Test
    fun `a type two 9x aggregates are mapped to has its walk recorded once both completed`() = runTest {
        imported()
        val done = writer().let { listOf(it.writeAll(order), it.writeAll(cart)) }
        // The 9.x cart mapped to the V10 order too.
        val merged = NineXExample.map.let { map ->
            map.copy(
                aggregates = map.aggregates.map { if (it.to == "example.cart") it.copy(to = "example.order") else it }
            )
        }.let { MigrationPlan(it, NineXExample.manifest) }
        val orderType = NineXExample.orderModel.type
        writer(plan = merged).recordWalks(listOf(done[0]))
        log.accessWalks.walk(orderType)!!.schema.assert().isEqualTo(IMPORTING)
        writer(plan = merged).recordWalks(done)
        log.accessWalks.walk(orderType)!!.walked.assert().isEqualTo(2)
    }

    @Test
    fun `writing again catches up on nothing, and a restart finds every snapshot there`() = runTest {
        imported()
        writer().writeAll(order)
        writer().writeAll(order).also {
            it.caughtUp.assert().isTrue()
            it.render().assert().startsWith(
                "example-service.order snapshots caught up: 0 instances the V10 log changed since, 0 V10 snapshots " +
                    "written, 0 already there, ",
            ).contains("instances/s in ").contains("; worker time: ")
        }
        writer(options = ImportOptions(restart = true)).writeAll(order).also {
            it.caughtUp.assert().isFalse()
            it.written.assert().isEqualTo(0)
            it.skipped.assert().isEqualTo(1)
        }
    }

    @Test
    fun `once a walk has completed, a run writes the snapshots of the instances the log changed since`() = runTest {
        imported()
        writer().also {
            it.writeAll(order)
            it.writeAll(cart)
        }
        val walked = checkpoints.load().snapshotsOf(order)!!.heads!!
        walked.assert().isNotEmpty()
        // 9.x commits once more, and the tail brings it in.
        val last = streams.last { it.aggregate == order }
        val late = last.copy(
            id = "late",
            version = last.version + 1,
            commandId = "late",
            requestId = "late",
            createTime = System.currentTimeMillis(),
        )
        val source = InMemoryNineXEventSource(streams + late)
        EventStreamImporter(source, NineXExample.plan, { log }, checkpoints).tailOnce(order)
        // A page of one: the changed instance's stamp is written as soon as it is held.
        writer(source, ImportOptions(pageSize = 1)).writeAll(order).also {
            it.caughtUp.assert().isTrue()
            it.written.assert().isEqualTo(1)
            it.done.assert().isTrue()
        }
        val ref = NineXExample.orderModel.type.ref(late.aggregateId.tenantId, late.aggregateId.id)
        store.load(ref)!!.version.assert().isEqualTo(late.version)
        // Only the stream the tail brought in is stamped: the ones before it hold the same attributes already.
        log.read(ref).toList().map { it.accessVersion }.assert().containsExactly(4, 4, 4, 4, 5)
        // The cart's log did not change.
        writer(source).writeAll(cart).written.assert().isEqualTo(0)
        checkpoints.load().snapshotsOf(order)!!.also {
            it.heads.assert().isNotEqualTo(walked)
            it.written.assert().isEqualTo(2)
        }
        writer(source).writeAll(order).written.assert().isEqualTo(0)
    }

    @Test
    fun `a catch-up whose instance does not rebuild records it, and the next run writes it first`() = runTest {
        imported()
        writer().writeAll(cart)
        val walked = checkpoints.load().snapshotsOf(cart)!!.heads
        // A cart the log holds since, whose last event the V10 model does not read.
        val unreadable = InMemoryNineXEventSource(streams + NineXExample.cartRemoving("cart-null", "[null]"))
        EventStreamImporter(unreadable, NineXExample.plan, { log }, checkpoints, ImportOptions(restart = true))
            .importAll(cart)
        val failing = NineXAggregateId("cart-null", "(0)")
        val caughtUp = writer().writeAll(cart).also {
            it.caughtUp.assert().isTrue()
            it.failed.assert().isEqualTo(1)
            it.failedInstances.assert().containsExactly(failing)
        }
        // The catch-up moved on, the instance recorded: the next run writes it first, and reads no entry again.
        val heads = checkpoints.load().snapshotsOf(cart)!!.heads.also { it.assert().isNotEqualTo(walked) }
        writer().writeAll(cart).also {
            it.retried.assert().isEqualTo(1)
            it.failedInstances.assert().containsExactly(failing)
        }
        checkpoints.load().snapshotsOf(cart)!!.also {
            it.heads.assert().isEqualTo(heads)
            it.failedInstances.assert().containsExactly(failing)
        }
        caughtUp.render().assert().contains(", 1 failed: (0)/cart-null, ").contains("instances/s in ")
        printed.last().assert().startsWith("FAILED example.cart/(0)/cart-null, the 9.x instance ")
    }

    @Test
    fun `an instance the map excludes has no snapshot`() = runTest {
        val empty = streams.first { it.aggregate == order && it.version == 1 }.let {
            it.copy(id = "empty", aggregateId = it.aggregateId.copy(id = ""))
        }
        val source = InMemoryNineXEventSource(streams + empty)
        val excluding = NineXExample.planExcluding(RefusedIds.EMPTY)
        imported(source, excluding)
        writer(source, plan = excluding).writeAll(order).written.assert().isEqualTo(1)
    }

    @Test
    fun `excluding the empty id leaves the instance whose id is its name a snapshot`() = runTest {
        val named = listOf("", RefusedIds.EMPTY).mapIndexed { index, id ->
            streams.first { it.aggregate == order && it.version == 1 }.let {
                it.copy(id = "s-$index", aggregateId = it.aggregateId.copy(id = id), requestId = "r-$index")
            }
        }
        val source = InMemoryNineXEventSource(streams + named)
        val excluding = NineXExample.planExcluding(RefusedIds.EMPTY)
        imported(source, excluding)
        writer(source, plan = excluding).writeAll(order).written.assert().isEqualTo(2)
        store.load(NineXExample.orderModel.type.ref("(0)", RefusedIds.EMPTY))!!.version.assert().isEqualTo(1)
    }

    @Test
    fun `snapshots need the full import, and every instance whose snapshot is not written is reported`() = runTest {
        assertThrows<MigrationException> { writer().writeAll(order) }.message!!.assert()
            .contains("run the import before writing snapshots")
        // A cart the import copied as 9.x stored it, whose last event the V10 model does not read.
        val unreadable = NineXExample.cartRemoving("cart-null", "[null]")
        imported(InMemoryNineXEventSource(streams + unreadable))
        val missing = (1..2).map { n ->
            streams.first { it.aggregate == order && it.version == 1 }
                .let { it.copy(id = "later-$n", aggregateId = it.aggregateId.copy(id = "later-$n")) }
        }
        val ahead = InMemoryNineXEventSource(streams + unreadable + missing)
        writer(ahead, ImportOptions(pageSize = 1)).also { writer ->
            writer.writeAll(order).also {
                it.written.assert().isEqualTo(1)
                it.failed.assert().isEqualTo(2)
                it.done.assert().isTrue()
                it.render().assert().startsWith(
                    "example-service.order snapshots done: 3 instances, 1 V10 snapshots written, 0 already there, " +
                        "2 failed: (0)/later-1, (0)/later-2, ",
                ).contains("instances/s in ").contains("; worker time: ")
            }
            writer.writeAll(cart).failed.assert().isEqualTo(1)
        }
        printed.assert().contains(
            "FAILED example.order/(0)/later-1, the 9.x instance example-service.order/(0)/later-1 has no complete " +
                "history in the V10 log: 9.x wrote it after the import, so run the tail (tail --once), then snapshot " +
                "again.",
            "FAILED example.order/(0)/later-2, the 9.x instance example-service.order/(0)/later-2 has no complete " +
                "history in the V10 log: 9.x wrote it after the import, so run the tail (tail --once), then snapshot " +
                "again.",
        )
        printed.last().assert().startsWith(
            "FAILED example.cart/(0)/cart-null, the 9.x instance example-service.cart/(0)/cart-null: " +
                "example.cart/(0)/cart-null v4: the event example.cart.CartItemRemoved@1 does not read: ",
        ).contains("productIds")
        // The walk completed, keeping where it started and the instances it could not write (SnapshotFailuresTest).
        checkpoints.load().snapshotsOf(order)!!.also {
            it.completed.assert().isTrue()
            it.heads.assert().isNotNull()
            it.failedInstances!!.map { id -> id.id }.assert().containsExactly("later-1", "later-2")
        }
    }

    @Test
    fun `snapshot progress reports rate, share, ETA on intermediate pages and phase timings when done (#7955)`() =
        runTest {
            val extra = (1..3).map { n ->
                streams.first { it.aggregate == order && it.version == 1 }
                    .let { it.copy(id = "extra-$n", aggregateId = it.aggregateId.copy(id = "extra-$n")) }
            }
            val many = InMemoryNineXEventSource(streams + extra)
            imported(many)
            var now = 10_000L
            val lines = mutableListOf<String>()
            val done = SnapshotWriter(
                source = many,
                plan = NineXExample.plan,
                models = models,
                logOf = { log },
                storeOf = { store },
                checkpoints = checkpoints,
                options = ImportOptions(pageSize = 2),
                progress = { lines += it.render() },
                clock = { now.also { now += 1_000L } },
                codec = EventCodec(),
            ).writeAll(order)

            done.total.assert().isEqualTo(4L)
            done.handledInRun.assert().isEqualTo(4L)
            lines.first().assert()
                .contains("example-service.order snapshots: 2 instances")
                .contains("instances/s (50.0% of 4, ETA ")
            lines.last().assert()
                .contains("example-service.order snapshots done: 4 instances")
                .contains("instances/s in ")
                .contains("; worker time: read 9.x ids ")
        }

    @Test
    fun `writing snapshots tolerates inter-node clock skew where later stream precedes firstEventTime (#11568)`() =
        runTest {
            val cartStreams = streams.filter { it.aggregate == cart }.take(3)
            val firstTime = cartStreams.first().createTime
            val skewed = listOf(
                cartStreams[0],
                cartStreams[1].copy(createTime = firstTime - 5L),
                cartStreams[2].copy(createTime = firstTime - 2L),
            )
            val source = InMemoryNineXEventSource(skewed)
            EventStreamImporter(source, NineXExample.plan, { log }, checkpoints).importAll(cart)

            val done = writer(source).writeAll(cart)
            done.written.assert().isEqualTo(1L)
            done.failed.assert().isEqualTo(0L)

            val id = skewed.first().aggregateId
            val snapshot = store.load(NineXExample.cartModel.type.ref(id.tenantId, id.id))!!
            snapshot.version.assert().isEqualTo(3)
            snapshot.firstEventTime.assert().isEqualTo(firstTime)
            snapshot.lastEventTime.assert().isEqualTo(firstTime - 2L)
        }
}
