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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.migrate.example.CartItem
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.runtime.access.AccessSchema
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.snapshot.LogProgress
import me.ahoo.wow.runtime.snapshot.SnapshotMaintenance
import me.ahoo.wow.runtime.snapshot.SnapshotOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.spi.access.AccessWalk.Companion.IMPORTING
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours

/** What a snapshot run says of the snapshots it computed without a field of their events. */
internal class IncompleteSnapshotsTest : MigrateDataFixtures() {
    private val cart = NineXAggregate("example-service", "cart")
    private val cartType = NineXExample.cartModel.type
    private val incomplete = IncompleteSnapshots()

    private fun without(vararg fields: String) =
        SnapshotWriter.Written(saved = true, pending = true, stamp = null, leftOut = fields.toSet())

    private fun warning(): String? = incomplete.warning(cart, cartType)

    @Test
    fun `complete snapshots and failed instances are not warned of`() {
        incomplete.add(listOf(null, SnapshotWriter.Written(saved = true, pending = false, stamp = null)))

        incomplete.count.assert().isEqualTo(0)
        warning().assert().isNull()
    }

    @Test
    fun `the warning counts the incomplete snapshots of every page and names each field once, sorted`() {
        incomplete.add(listOf(without("E:C.b", "E:C.a"), null, without()))
        incomplete.add(listOf(without("E:C.b")))

        incomplete.count.assert().isEqualTo(2)
        warning().assert().isEqualTo(
            "WARNING example-service.cart: 2 V10 snapshots of example.cart are incomplete, as no class of the V10 " +
                "model reads these fields of their events: E:C.a, E:C.b. The snapshot table stays rebuilding: true " +
                "(Wow-Freshness: rebuilding) until each field is read by a property or named in " +
                "@JsonIgnoreProperties on its class.",
        )
        incomplete.warning(cart, cartType, hasAccess = true).assert().isEqualTo(
            "WARNING example-service.cart: 2 V10 snapshots of example.cart are incomplete, as no class of the V10 " +
                "model reads these fields of their events: E:C.a, E:C.b. The snapshot table stays rebuilding: true " +
                "(Wow-Freshness: rebuilding), and @Access attributes are withheld, until each field is read by a " +
                "property or named in @JsonIgnoreProperties on its class.",
        )
    }

    @Test
    fun `more fields than a person reads are cut to the first by name, whatever was added first`() {
        (130 downTo 1).forEach { incomplete.add(listOf(without("E:C.k%03d".format(it)))) }

        incomplete.count.assert().isEqualTo(130)
        warning()!!.assert().contains("E:C.k001, ", ", E:C.k128 and more. ").doesNotContain("k129", "k130")
    }

    /** The kernel gives a state that lacks more fields than it names `*` in their place. */
    @Test
    fun `a state that lacks too many fields to name says there are more`() {
        incomplete.add(listOf(without("*")))
        warning()!!.assert().contains("their events: too many to name. ").doesNotContain("*")

        incomplete.add(listOf(without("E:C.a")))
        incomplete.count.assert().isEqualTo(2)
        warning()!!.assert().contains("their events: E:C.a and more. ").doesNotContain("*")
    }

    @Test
    fun `a run writes incomplete snapshots, leaves their table rebuilding, warns and is done`(): Unit = runBlocking {
        val noted = WowJson.mapper.readTree("""{"changed":{"productId":"p","quantity":2,"note":"secret"}}""")
        NineXExample.cartAs("cart-noted").map { stream ->
            stream.copy(
                events = stream.events.map {
                    if (it.name == "cart_quantity_changed") it.copy(body = noted) else it
                },
            )
        }.forEach(source::add)

        run("import", "--config", config().toString(), "--snapshots").assert().describedAs(printed)
            .isEqualTo(MigrateData.OK)

        printed.lines().single { it.startsWith("WARNING example-service.cart: 1 V10 snapshots of example.cart ") }
            .assert().contains("${CartItem::class.java.name}.note").doesNotContain("secret")
        printed.assert().contains("Snapshots done.")
        val id = NineXExample.cartAs("cart-noted").first().aggregateId
        store.load(cartType.ref(id.tenantId, id.id))!!.incomplete.assert().isTrue()
        store.rebuilds.table(cartType)!!.rebuilding.assert().isTrue()
    }

    private fun regionPlan(): MigrationPlan = MigrationPlan(
        NineXExample.map,
        NineXExample.manifest.copyWith(
            contexts = NineXExample.manifest.contexts.map { ctx ->
                ctx.copyWith(
                    aggregates = ctx.aggregates.map { agg ->
                        if (agg.name != "cart") {
                            agg
                        } else {
                            agg.copyWith(
                                access = listOf(AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING)),
                            )
                        }
                    },
                )
            },
        ),
    )

    @Test
    fun `a catch-up with unread fields on an already-completed access walk warns that unstamped streams go to wow_access`(): Unit =
        runBlocking {
            val order = NineXAggregate("example-service", "order")
            val streams = NineXExample.streams()
            val cartRef = streams.first { it.aggregate == cart }.aggregateId.let { cartType.ref(it.tenantId, it.id) }
            val regionPlan = regionPlan()
            val checkpoints = InMemoryCheckpointRepository()
            val initial = InMemoryNineXEventSource(streams)
            EventStreamImporter(initial, regionPlan, { log }, checkpoints).also {
                it.importAll(order)
                it.importAll(cart)
            }
            val regionModel = NineXExample.cartModelWithRegion { "east" }
            val regionModels = MigrationModels(listOf(NineXExample.orderModel, regionModel))
            val reported = mutableListOf<String>()
            fun regionWriter(src: NineXEventSource) = SnapshotWriter(
                src,
                regionPlan,
                regionModels,
                { log },
                { store },
                checkpoints,
                report = reported::add,
                codec = EventCodec(),
            )

            // Clean dual run completes the access walk for cart.
            regionWriter(initial).also { first ->
                first.recordWalks(listOf(first.writeAll(order), first.writeAll(cart)))
            }
            log.accessWalks.walk(cartType)!!.also {
                it.completed.assert().isTrue()
                it.schema.assert().isEqualTo(AccessSchema.of(regionModel))
            }

            // Tail imports v5 with an unread field; final snapshot catch-up leaves v5 unstamped and warns.
            val added = streams.first { it.aggregate == cart }
            val late = added.copy(
                id = "late-coupon",
                version = streams.last { it.aggregate == cart }.version + 1,
                commandId = "late-coupon",
                requestId = "late-coupon",
                createTime = System.currentTimeMillis(),
                events = listOf(
                    added.events.single().copy(
                        body = (added.events.single().body as ObjectNode).deepCopy().put("coupon", "C-2"),
                    ),
                ),
            )
            val tailed = InMemoryNineXEventSource(streams + late)
            EventStreamImporter(tailed, regionPlan, { log }, checkpoints).tailOnce(cart)
            reported.clear()

            regionWriter(tailed).also { catchUp ->
                catchUp.recordWalks(listOf(catchUp.writeAll(order), catchUp.writeAll(cart)))
            }

            log.read(cartRef).toList().last().access.assert().isNull()
            log.accessWalks.walk(cartType)!!.completed.assert().isTrue()
            val warnings = reported.filter { it.startsWith("WARNING ") }
            warnings.assert().hasSize(2)
            warnings.first().assert().contains("example-service.cart", "@Access", "coupon")
            warnings.last().assert().contains(cartType.toString(), "already recorded as completed", "wow.access")
        }

    @Test
    fun `clean runs and absent tables skip rebuilds pending scan in O(1)`(): Unit = runBlocking {
        val pendingCalls = AtomicInteger(0)
        val countingStore = object : SnapshotStore by store {
            override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by store {
                override suspend fun pending(
                    type: AggregateType,
                    epoch: Int,
                    after: AggregateRef?,
                    limit: Int,
                ): List<PendingSnapshot> {
                    pendingCalls.incrementAndGet()
                    return store.pending(type, epoch, after, limit)
                }
            }
        }
        val order = NineXAggregate("example-service", "order")
        val initial = InMemoryNineXEventSource(NineXExample.streams())
        val checkpoints = InMemoryCheckpointRepository()
        EventStreamImporter(initial, NineXExample.plan, { log }, checkpoints).also {
            it.importAll(order)
            it.importAll(cart)
        }
        val models = MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel))
        val firstWriter =
            SnapshotWriter(
                initial,
                NineXExample.plan,
                models,
                { log },
                { countingStore },
                checkpoints,
                codec = EventCodec()
            )

        // Brand-new clean Run 1 (newly claimed) never scans rebuilds.pending.
        firstWriter.recordWalks(listOf(firstWriter.writeAll(order), firstWriter.writeAll(cart)))
        pendingCalls.get().assert().isEqualTo(0)

        // Once V10 seals the tables, a new writer's clean catch-up Run 2 also never scans rebuilds.pending.
        listOf(NineXExample.orderModel.type, cartType).forEach { type ->
            val current = checkNotNull(store.rebuilds.table(type))
            store.rebuilds.replace(type, current, current.finished()).assert().isTrue()
        }
        val secondWriter =
            SnapshotWriter(
                initial,
                NineXExample.plan,
                models,
                { log },
                { countingStore },
                checkpoints,
                codec = EventCodec()
            )
        secondWriter.recordWalks(listOf(secondWriter.writeAll(order), secondWriter.writeAll(cart)))
        pendingCalls.get().assert().isEqualTo(0)

        // Absent table (e.g. empty/excluded aggregate under ddl: validate) never touches rebuilds.pending.
        val emptyStore = me.ahoo.wow.kernel.memory.InMemorySnapshotStore()
        val emptyCounting = object : SnapshotStore by emptyStore {
            override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by emptyStore {
                override suspend fun pending(
                    type: AggregateType,
                    epoch: Int,
                    after: AggregateRef?,
                    limit: Int,
                ): List<PendingSnapshot> {
                    pendingCalls.incrementAndGet()
                    return emptyStore.pending(type, epoch, after, limit)
                }
            }
        }
        SnapshotTableClaims.hasPending(emptyCounting, NineXExample.cartModel).assert().isFalse()
        pendingCalls.get().assert().isEqualTo(0)
    }

    @Test
    fun `run 2 of an empty aggregate with a zero-written prior checkpoint skips rebuilds pending scan`(): Unit =
        runBlocking {
            val pendingCalls = AtomicInteger(0)
            val emptyStore = me.ahoo.wow.kernel.memory.InMemorySnapshotStore()
            val countingStore = object : SnapshotStore by emptyStore {
                override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by emptyStore {
                    override suspend fun pending(
                        type: AggregateType,
                        epoch: Int,
                        after: AggregateRef?,
                        limit: Int,
                    ): List<PendingSnapshot> {
                        pendingCalls.incrementAndGet()
                        return emptyStore.pending(type, epoch, after, limit)
                    }
                }
            }
            val emptySource = InMemoryNineXEventSource(emptyList())
            val checkpoints = InMemoryCheckpointRepository()
            val checkpointStore = InMemoryCheckpointStore()
            val order = NineXAggregate("example-service", "order")
            EventStreamImporter(emptySource, NineXExample.plan, { log }, checkpoints).also {
                it.importAll(order)
                it.importAll(cart)
            }
            // Stream past ImportCutover keeps table == null on Run 1 while Run 1 saves a 0-written checkpoint.
            appendPastCutover()
            val models = MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel))
            fun writer() = SnapshotWriter(
                emptySource,
                NineXExample.plan,
                models,
                { log },
                { countingStore },
                checkpoints,
                checkpointStore = { checkpointStore },
                codec = EventCodec(),
            )

            writer().also { w -> w.recordWalks(listOf(w.writeAll(order), w.writeAll(cart))) }
            emptyStore.rebuilds.table(cartType).assert().isNull()
            checkpoints.load().snapshotsOf(cart)!!.also {
                it.written.assert().isEqualTo(0L)
                it.skipped.assert().isEqualTo(0L)
            }
            writer().also { w -> w.recordWalks(listOf(w.writeAll(order), w.writeAll(cart))) }
            pendingCalls.get().assert().isEqualTo(0)
        }

    private suspend fun standbyMaintenance(
        regionModel: me.ahoo.wow.kernel.AggregateModel<*>,
        checkpointStore: InMemoryCheckpointStore,
    ): SnapshotMaintenance {
        val group = LeaseGroup.of("example-service", NineXExample.CONTEXT)
        val codec = EventCodec()
        val models = listOf(NineXExample.orderModel, regionModel)
        val leases = InMemoryLeaseStore()
        val options = SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours)
        val membership = ModelMembership(group, "standby-1", models, leases, options.memberTtl)
        membership.heartbeat()
        return SnapshotMaintenance(
            context = NineXExample.CONTEXT,
            group = group,
            node = "standby-1",
            models = models,
            targets = SnapshotTargets.single(store),
            kernel = Kernel(log, codec),
            codec = codec,
            log = log,
            leases = leases,
            progress = listOf(LogProgress(group, log, checkpointStore, InMemoryFailureLedger())),
            membership = membership,
            options = options,
        )
    }

    private suspend fun appendPastCutover() {
        val addedEvent = EventRecord("example.cart.CartItemAdded", 1, """{"added":{"productId":"p","quantity":1}}""")
        log.append(
            EventStreamRecord(
                ref = cartType.ref("(0)", "v10-past-cutover"),
                version = 1,
                commandId = "cmd-past",
                commandType = "example.cart.AddCartItem",
                requestId = "req-past",
                commitTime = System.currentTimeMillis(),
                scope = Scope("v10-customer"),
                events = listOf(addedEvent),
            ),
        )
    }

    @Test
    fun `dual-run pre-claim and standby-claimed catch-ups still detect epoch-0 pending snapshots`(): Unit =
        runBlocking {
            val order = NineXAggregate("example-service", "order")
            val partialStreams = NineXExample.streams().map { stream ->
                if (stream.aggregate != cart || stream.version > 1) return@map stream
                val added = stream.events.single()
                stream.copy(
                    events = listOf(added.copy(body = (added.body as ObjectNode).deepCopy().put("coupon", "C-1"))),
                )
            }
            val regionPlan = regionPlan()
            val checkpoints = InMemoryCheckpointRepository()
            val checkpointStore = InMemoryCheckpointStore()
            val cutover = CutoverRecorder(listOf(NineXExample.CONTEXT)) { checkpointStore }
            val src = InMemoryNineXEventSource(partialStreams)
            EventStreamImporter(src, regionPlan, { log }, checkpoints, cutover = cutover).also {
                it.importAll(order)
                it.importAll(cart)
            }
            cutover.record()
            // Stream past ImportCutover prevents first snapshot from claiming the table (table stays null, epoch 0).
            appendPastCutover()
            val regionModel = NineXExample.cartModelWithRegion { "east" }
            val regionModels = MigrationModels(listOf(NineXExample.orderModel, regionModel))
            val reported = mutableListOf<String>()
            fun regionWriter() = SnapshotWriter(
                src,
                regionPlan,
                regionModels,
                { log },
                { store },
                checkpoints,
                report = reported::add,
                checkpointStore = { checkpointStore },
                codec = EventCodec(),
            )

            // Run 1 writes partial @Access row at epoch 0 with table == null; walk stays IMPORTING.
            regionWriter().also { w -> w.recordWalks(listOf(w.writeAll(order), w.writeAll(cart))) }
            store.rebuilds.table(cartType).assert().isNull()
            log.accessWalks.walk(cartType)!!.schema.assert().isEqualTo(IMPORTING)

            // Run 2 (table still null, incomplete == 0): hasPriorCheckpoint catches epoch-0 pending row.
            reported.clear()
            regionWriter().also { w -> w.recordWalks(listOf(w.writeAll(order), w.writeAll(cart))) }
            log.accessWalks.walk(cartType)!!.schema.assert().isEqualTo(IMPORTING)
            reported.any { it.startsWith("WARNING $cartType:") && "holds pending snapshots" in it }.assert().isTrue()

            // Standby V10 node claims epoch 1 (rebuilding = true, marks = 0); Run 3 still catches epoch-0 pending row.
            val standby = standbyMaintenance(regionModel, checkpointStore)
            standby.prepare(standby = true).assert().isEmpty()
            store.rebuilds.table(cartType)!!.also {
                it.epoch.assert().isEqualTo(1)
                it.rebuilding.assert().isTrue()
                it.marks.assert().isEqualTo(0L)
            }
            reported.clear()
            regionWriter().also { w -> w.recordWalks(listOf(w.writeAll(order), w.writeAll(cart))) }
            log.accessWalks.walk(cartType)!!.schema.assert().isEqualTo(IMPORTING)
            reported.any { it.startsWith("WARNING $cartType:") && "holds pending snapshots" in it }.assert().isTrue()
            standby.stop()
        }

    @Test
    fun `open in-progress walk is not falsely warned as already completed, and pending warning covers epoch bumps`(): Unit =
        runBlocking {
            val order = NineXAggregate("example-service", "order")
            val regionPlan = regionPlan()
            val checkpoints = InMemoryCheckpointRepository()
            val initial = InMemoryNineXEventSource(NineXExample.streams())
            EventStreamImporter(initial, regionPlan, { log }, checkpoints).also {
                it.importAll(order)
                it.importAll(cart)
            }
            val regionModel = NineXExample.cartModelWithRegion { "east" }
            val regionModels = MigrationModels(listOf(NineXExample.orderModel, regionModel))
            val reported = mutableListOf<String>()
            fun regionWriter(fp: String) = SnapshotWriter(
                initial,
                regionPlan,
                regionModels,
                { log },
                { store },
                checkpoints,
                report = reported::add,
                fingerprint = fp,
                codec = EventCodec(),
            )

            // Run 1 writes cleanly; simulate a V10 node holding an open (incomplete) walk for the same schema.
            regionWriter("fp-1").also { w ->
                w.writeAll(order)
                w.writeAll(cart)
            }
            val importing = checkNotNull(log.accessWalks.walk(cartType))
            val openWalk = importing.claimed(AccessSchema.of(regionModel), emptyMap(), completed = false)
            log.accessWalks.replace(cartType, importing, openWalk).assert().isTrue()

            // Run 2 with new fingerprint bumps epoch to 2 (pending rows without unread fields).
            reported.clear()
            regionWriter("fp-2").also { w -> w.recordWalks(listOf(w.writeAll(order), w.writeAll(cart))) }

            reported.any { it.startsWith("WARNING $cartType:") && "check --decode" in it }.assert().isTrue()
            reported.none { "already recorded as completed" in it }.assert().isTrue()
            IncompleteSnapshots.completedWalkWarning(cartType, "region:string", incomplete = 0L).assert()
                .contains("claim epoch change", "wow.access").doesNotContain("without fields")
        }
}
