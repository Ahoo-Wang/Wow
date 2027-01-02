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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.migrate.example.CartItem
import me.ahoo.wow.migrate.example.CartItemRemoved
import me.ahoo.wow.migrate.example.CartQuantityChanged
import me.ahoo.wow.migrate.example.CartState
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.runtime.access.AccessSchema
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.snapshot.LogProgress
import me.ahoo.wow.runtime.snapshot.SnapshotMaintenance
import me.ahoo.wow.runtime.snapshot.SnapshotOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.access.AccessWalk.Companion.IMPORTING
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneId
import kotlin.time.Duration.Companion.hours

/** Snapshot table claim-epoch alignment and rebuild-mark tests for [SnapshotWriter] (#11482). */
class SnapshotWriterClaimTest {
    private val order = NineXAggregate("example-service", "order")
    private val cart = NineXAggregate("example-service", "cart")
    private val streams = NineXExample.streams()
    private val cartType = NineXExample.cartModel.type
    private val cartRef = streams.first { it.aggregate == cart }.aggregateId.let { cartType.ref(it.tenantId, it.id) }
    private val events = InMemoryNineXEventSource(streams)
    private val log = InMemoryEventLog(4)
    private val store = InMemorySnapshotStore()
    private val checkpoints = InMemoryCheckpointRepository()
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
        target: SnapshotStore = store,
        models: MigrationModels = this.models,
        fingerprint: String? = null,
        checkpointStore: (suspend () -> CheckpointStore)? = null,
        report: (String) -> Unit = {},
    ) = SnapshotWriter(
        source,
        plan,
        models,
        { log },
        { target },
        checkpoints,
        options,
        report = report,
        fingerprint = fingerprint,
        checkpointStore = checkpointStore,
        codec = EventCodec(),
    )

    private suspend fun maintenance(
        targetStore: InMemorySnapshotStore = store,
        modelList: List<AggregateModel<*>> = listOf(NineXExample.orderModel, NineXExample.cartModel),
    ): SnapshotMaintenance {
        val group = LeaseGroup.of("example-service", NineXExample.CONTEXT)
        val codec = EventCodec()
        val leases = InMemoryLeaseStore()
        val options = SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours)
        val membership = ModelMembership(group, "node-1", modelList, leases, options.memberTtl)
        membership.heartbeat()
        return SnapshotMaintenance(
            context = NineXExample.CONTEXT,
            group = group,
            node = "node-1",
            models = modelList,
            targets = SnapshotTargets.single(targetStore),
            kernel = Kernel(log, codec),
            codec = codec,
            log = log,
            leases = leases,
            progress = listOf(LogProgress(group, log, InMemoryCheckpointStore(), InMemoryFailureLedger())),
            membership = membership,
            options = options,
        )
    }

    /** The carts' table as a node claimed it for state [revision] at [epoch], sealed unless [rebuilding]. */
    private suspend fun cartsClaimed(
        epoch: Int,
        rebuilding: Boolean,
        revision: Int = NineXExample.cartModel.stateRevision,
    ): SnapshotTable {
        val claimed = SnapshotTable.of(
            revision = revision,
            accessSchema = AccessSchema.of(NineXExample.cartModel),
            epoch = epoch,
            rebuilding = rebuilding,
            backfilled = !rebuilding,
            fill = SnapshotFill.SUBSCRIPTION,
        )
        store.rebuilds.replace(cartType, null, claimed).assert().isTrue()
        return claimed
    }

    private suspend fun pendingCarts(epoch: Int) =
        store.rebuilds.pending(cartType, epoch = epoch, limit = 10).map { it.ref }

    /** [store] with its rebuild control plane replaced by [plane]. */
    private fun controlledBy(plane: SnapshotRebuildStore): SnapshotStore = object : SnapshotStore by store {
        override val rebuilds: SnapshotRebuildStore = plane
    }

    /** A node whose model is [raised] claims the carts' table anew over the migrated snapshots and rewrites each. */
    private suspend fun rebuiltFor(raised: AggregateModel<*>) {
        imported()
        writer().writeAll(cart).written.assert().isEqualTo(1)
        store.load(cartRef)!!.epoch.assert().isEqualTo(1)

        val node = maintenance(modelList = listOf(NineXExample.orderModel, raised))
        node.prepare().assert().isEmpty()
        val claimed = store.rebuilds.table(cartType)!!
        claimed.epoch.assert().isEqualTo(2)
        claimed.revision.assert().isEqualTo(raised.stateRevision)
        claimed.accessSchema.assert().isEqualTo(AccessSchema.of(raised))
        claimed.rebuilding.assert().isTrue()
        pendingCarts(epoch = 2).assert().containsExactly(cartRef)

        node.maintain()
        store.load(cartRef)!!.also {
            it.epoch.assert().isEqualTo(2)
            it.stateRevision.assert().isEqualTo(raised.stateRevision)
        }
        pendingCarts(epoch = 2).assert().isEmpty()
        store.rebuilds.table(cartType)!!.rebuilding.assert().isFalse()
        node.stop()
    }

    @Test
    fun `offline migrated snapshots claim the table epoch so V10 startup leaves nothing pending for rebuild (#11482)`() =
        runTest {
            imported()
            val orderType = NineXExample.orderModel.type
            writer().writeAll(order).written.assert().isEqualTo(1)

            val claimed = store.rebuilds.table(orderType)
            claimed.assert().isNotNull()
            claimed!!.revision.assert().isEqualTo(NineXExample.orderModel.stateRevision)
            claimed.accessSchema.assert().isEqualTo(AccessSchema.of(NineXExample.orderModel))
            claimed.epoch.assert().isEqualTo(1)
            store.rebuilds.pending(orderType, epoch = claimed.epoch, limit = 10).assert().isEmpty()

            val node = maintenance()
            node.prepare(standby = false).assert().isEmpty()
            store.rebuilds.pending(orderType, epoch = 1, limit = 10).assert().isEmpty()
            node.maintain()
            store.rebuilds.table(orderType)!!.rebuilding.assert().isFalse()
            node.stop()
        }

    @Test
    fun `online migrated snapshots adopt the standby host's claimed epoch so activation rebuilds nothing (#11482)`() =
        runTest {
            imported()
            val orderType = NineXExample.orderModel.type
            val node = maintenance()
            // Standby start claims the table at epoch 1 before migrate-data snapshot runs.
            node.prepare(standby = true).assert().isEmpty()
            store.rebuilds.table(orderType)!!.epoch.assert().isEqualTo(1)

            writer().writeAll(order).written.assert().isEqualTo(1)
            store.rebuilds.pending(orderType, epoch = 1, limit = 10).assert().isEmpty()

            // Activation settles writers and starts maintenance: zero pending snapshots, immediate seal.
            node.prepare(standby = false).assert().isEmpty()
            node.maintain()
            store.rebuilds.table(orderType)!!.rebuilding.assert().isFalse()
            node.stop()
        }

    @Test
    fun `migrated snapshots do not forge a foreign model's claim epoch (#11482)`() = runTest {
        imported()
        val orderType = NineXExample.orderModel.type
        store.rebuilds.prepare(orderType)
        store.rebuilds.replace(
            orderType,
            null,
            SnapshotTable.of(
                revision = NineXExample.orderModel.stateRevision,
                accessSchema = "region:string",
                epoch = 2,
                rebuilding = true,
                backfilled = false,
                fill = SnapshotFill.SUBSCRIPTION,
            ),
        ).assert().isTrue()

        writer().writeAll(order).written.assert().isEqualTo(1)
        val id = streams.first { it.aggregate == order }.aggregateId
        val ref = orderType.ref(id.tenantId, id.id)
        store.load(ref)!!.epoch.assert().isEqualTo(0)
        store.rebuilds.pending(orderType, epoch = 2, limit = 10).map { it.ref }.assert().containsExactly(ref)
    }

    @Test
    fun `a node of a raised state revision claims the migrated table anew and rebuilds it (#11482)`() = runTest {
        rebuiltFor(NineXExample.raisedCartModel(state = 2))
    }

    @Test
    fun `a node of another access schema claims the migrated table anew and rebuilds it (#11482)`() = runTest {
        rebuiltFor(NineXExample.raisedCartModel(access = 2))
    }

    @Test
    fun `a catch-up and a restart write at the epoch the first run claimed, and mark nothing (#11482)`() = runTest {
        imported()
        writer().writeAll(cart)
        val claimed = store.rebuilds.table(cartType)
        val last = streams.last { it.aggregate == cart }
        val late = last.copy(
            id = "late",
            version = last.version + 1,
            commandId = "late",
            requestId = "late",
            createTime = System.currentTimeMillis(),
        )
        val source = InMemoryNineXEventSource(streams + late)
        EventStreamImporter(source, NineXExample.plan, { log }, checkpoints).tailOnce(cart)

        writer(source).writeAll(cart).also {
            it.caughtUp.assert().isTrue()
            it.written.assert().isEqualTo(1)
        }
        store.load(cartRef)!!.also {
            it.version.assert().isEqualTo(late.version)
            it.epoch.assert().isEqualTo(1)
        }
        writer(source, ImportOptions(restart = true)).writeAll(cart).skipped.assert().isEqualTo(1)

        pendingCarts(epoch = 1).assert().isEmpty()
        store.rebuilds.table(cartType).assert().isEqualTo(claimed)
    }

    @Test
    fun `migrated snapshots carry the epoch the table reached, whichever it is (#11482)`() = runTest {
        imported()
        val sealed = cartsClaimed(epoch = 3, rebuilding = false)

        writer().writeAll(cart).written.assert().isEqualTo(1)

        store.load(cartRef)!!.epoch.assert().isEqualTo(3)
        pendingCarts(epoch = 3).assert().isEmpty()
        // Nothing is left to a rebuild, so a table already sealed goes on answering.
        store.rebuilds.table(cartType).assert().isEqualTo(sealed)
    }

    @Test
    fun `a later run that finds no table leaves its claim to the nodes (#11482)`() = runTest {
        imported()
        writer().writeAll(cart)
        // The store was made anew: only a node knows whether its subscription passed what it holds no more.
        val anew = InMemorySnapshotStore()
        writer(target = anew).writeAll(cart).caughtUp.assert().isTrue()
        anew.table(cartType).assert().isNull()
        writer(options = ImportOptions(restart = true), target = anew).writeAll(cart).written.assert().isEqualTo(1)
        anew.table(cartType).assert().isNull()
        anew.load(cartRef)!!.epoch.assert().isEqualTo(0)
    }

    @Test
    fun `two 9x aggregates of one type claim its table once, the first of them to run (#11482)`() = runTest {
        imported()
        // The 9.x order mapped to the V10 cart too: the log holds none of its instances as carts.
        val merged = MigrationPlan(
            NineXExample.map.copy(
                aggregates = NineXExample.map.aggregates.map {
                    if (it.to == "example.order") it.copy(to = "example.cart") else it
                },
            ),
            NineXExample.manifest,
        )
        writer(plan = merged).writeAll(cart).written.assert().isEqualTo(1)
        val claimed = store.table(cartType)!!
        claimed.epoch.assert().isEqualTo(1)

        writer(plan = merged).writeAll(order).failed.assert().isEqualTo(1)
        store.table(cartType).assert().isEqualTo(claimed)

        // Made anew after the first of them ran, the store would hold the second's instances alone.
        val anew = InMemorySnapshotStore()
        checkpoints.update { it.copy(snapshots = it.snapshots - order.toString()) }
        writer(plan = merged, target = anew).writeAll(order)
        anew.table(cartType).assert().isNull()
    }

    @Test
    fun `an incomplete migrated snapshot is pending, and marks a sealed table rebuilding (#11482)`() = runTest {
        val source = InMemoryNineXEventSource(
            streams.map { stream ->
                if (stream.aggregate != cart || stream.version > 1) return@map stream
                val added = stream.events.single()
                stream.copy(
                    events = listOf(added.copy(body = (added.body as ObjectNode).deepCopy().put("coupon", "C-1"))),
                )
            },
        )
        imported(source)
        val sealed = cartsClaimed(epoch = 1, rebuilding = false)

        writer(source).writeAll(cart).written.assert().isEqualTo(1)

        store.load(cartRef)!!.incomplete.assert().isTrue()
        pendingCarts(epoch = 1).assert().containsExactly(cartRef)
        store.rebuilds.table(cartType).assert().isEqualTo(sealed.marked())

        // As a run stopped before its checkpoint moved: the store refuses the snapshot, still pending.
        writer(source, ImportOptions(restart = true)).writeAll(cart).skipped.assert().isEqualTo(1)
        store.rebuilds.table(cartType).assert().isEqualTo(sealed.marked().marked())
    }

    @Test
    fun `unclaimed migrated snapshots mark another model's sealed table, and a removed one is refused (#11482)`() =
        runTest {
            imported()
            val sealed = cartsClaimed(epoch = 2, rebuilding = false, revision = 2)

            writer().writeAll(cart).written.assert().isEqualTo(1)

            store.load(cartRef)!!.epoch.assert().isEqualTo(0)
            store.rebuilds.table(cartType).assert().isEqualTo(sealed.marked())

            val removed = sealed.copyWith(removed = true)
            store.rebuilds.replace(cartType, sealed.marked(), removed).assert().isTrue()
            val failure = assertThrows<MigrationException> {
                writer(options = ImportOptions(restart = true)).writeAll(cart)
            }
            failure.message!!.assert().contains(cartType.toString(), "removed", "snapshot.generation")
            store.rebuilds.table(cartType).assert().isEqualTo(removed)
        }

    @Test
    fun `a model fingerprint change without a revision bump reclaims the table so V10 re-derives access (#11482)`() =
        runTest {
            val manifestWithRegion = NineXExample.manifest.copyWith(
                contexts = NineXExample.manifest.contexts.map { ctx ->
                    ctx.copyWith(
                        aggregates = ctx.aggregates.map { agg ->
                            if (agg.name == "cart") {
                                agg.copyWith(
                                    access = listOf(
                                        AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING),
                                    ),
                                )
                            } else {
                                agg
                            }
                        },
                    )
                },
            )
            val regionPlan = MigrationPlan(NineXExample.map, manifestWithRegion)
            imported(plan = regionPlan)
            val beforeModel = NineXExample.cartModelWithRegion { "old-region" }
            val afterModel = NineXExample.cartModelWithRegion { "new-region" }
            val beforeModels = MigrationModels(listOf(NineXExample.orderModel, beforeModel))
            val afterModels = MigrationModels(listOf(NineXExample.orderModel, afterModel))

            writer(plan = regionPlan, models = beforeModels, fingerprint = "fp-1")
                .writeAll(cart).written.assert().isEqualTo(1)
            store.load(cartRef)!!.also {
                it.epoch.assert().isEqualTo(1)
                it.access["region"].assert().isEqualTo("old-region")
            }

            // Catch-up with fixed @Access derivation and new fingerprint bumps claim epoch from 1 to 2 and reports it.
            val reported = mutableListOf<String>()
            writer(plan = regionPlan, models = afterModels, fingerprint = "fp-2", report = reported::add)
                .writeAll(cart).caughtUp.assert().isTrue()
            reported.any { cartType.toString() in it && "claim epoch to 2" in it }.assert().isTrue()
            store.rebuilds.table(cartType)!!.also {
                it.epoch.assert().isEqualTo(2)
                it.rebuilding.assert().isTrue()
            }
            pendingCarts(epoch = 2).assert().containsExactly(cartRef)

            // V10 node starts with the fixed model, re-derives access attributes, and seals the table.
            val node = maintenance(modelList = listOf(NineXExample.orderModel, afterModel))
            node.prepare(standby = false).assert().isEmpty()
            node.maintain()
            store.load(cartRef)!!.also {
                it.epoch.assert().isEqualTo(2)
                it.access["region"].assert().isEqualTo("new-region")
            }
            store.rebuilds.table(cartType)!!.rebuilding.assert().isFalse()
            node.stop()
        }

    @Test
    fun `editing state ignore in the migration map keeps the snapshot fingerprint and table epoch unchanged (#11482)`(
        @TempDir dir: Path,
    ) = runTest {
        imported()
        val mapFile = dir.resolve("migration-map.json")
        val manifestFile = dir.resolve("manifest.json")
        val libDir = dir.resolve("lib")
        Files.createDirectories(libDir)
        Files.writeString(mapFile, "{}")
        Files.writeString(manifestFile, "{}")
        Files.writeString(libDir.resolve("models.jar"), "models")
        val config = MigrationConfig(
            map = mapFile.toString(),
            manifests = listOf(manifestFile.toString()),
            source = SourceConfig("mongodb://localhost", "nine_x"),
            target = TargetConfig(type = "postgres", jdbcUrl = "jdbc:postgresql://localhost/v10"),
            classpath = listOf(libDir.toString()),
        )

        val fp1 = ComparisonFingerprint.forSnapshots(config, ZoneId.of("UTC"), tool = null)
        writer(fingerprint = fp1).writeAll(cart).written.assert().isEqualTo(1)
        store.rebuilds.table(cartType)!!.epoch.assert().isEqualTo(1)

        // Operator signs off compare differences by editing state.ignore in migration-map.json.
        Files.writeString(mapFile, """{"state":{"ignore":["$.transient"]}}""")
        val fp2 = ComparisonFingerprint.forSnapshots(config, ZoneId.of("UTC"), tool = null)
        fp2.assert().isEqualTo(fp1)

        val reported = mutableListOf<String>()
        writer(fingerprint = fp2, report = reported::add).writeAll(cart).caughtUp.assert().isTrue()
        store.rebuilds.table(cartType)!!.epoch.assert().isEqualTo(1)
        reported.assert().isEmpty()
    }

    @Test
    fun `first run claims the table at epoch 1 when the log matches ImportCutover (#11482)`() = runTest {
        val checkpointStore = InMemoryCheckpointStore()
        val cutover = CutoverRecorder(listOf(NineXExample.CONTEXT)) { checkpointStore }
        EventStreamImporter(events, NineXExample.plan, { log }, checkpoints, cutover = cutover).also {
            it.importAll(order)
            it.importAll(cart)
        }
        cutover.record()
        // A resumed import pass over the same log keeps ImportCutover aligned with the log heads.
        val resumedCutover = CutoverRecorder(listOf(NineXExample.CONTEXT)) { checkpointStore }
        EventStreamImporter(
            events,
            NineXExample.plan,
            { log },
            checkpoints,
            ImportOptions(restart = true),
            cutover = resumedCutover,
        ).also {
            it.importAll(order)
            it.importAll(cart)
        }
        resumedCutover.record()

        writer(checkpointStore = { checkpointStore }).writeAll(cart).written.assert().isEqualTo(1)
        store.rebuilds.table(cartType)!!.also {
            it.epoch.assert().isEqualTo(1)
            it.rebuilding.assert().isTrue()
        }
        store.load(cartRef)!!.epoch.assert().isEqualTo(1)
    }

    @Test
    fun `first run skips claiming when the log holds commits past ImportCutover (#11482)`() = runTest {
        val checkpointStore = InMemoryCheckpointStore()
        val cutover = CutoverRecorder(listOf(NineXExample.CONTEXT)) { checkpointStore }
        EventStreamImporter(events, NineXExample.plan, { log }, checkpoints, cutover = cutover).also {
            it.importAll(order)
            it.importAll(cart)
        }
        cutover.record()
        // Append a new V10 stream past the recorded ImportCutover.
        log.append(
            EventStreamRecord(
                ref = cartType.ref("(0)", "v10-created-cart"),
                version = 1,
                commandId = "v10-cmd-1",
                commandType = "example.cart.AddCartItem",
                requestId = "v10-req-1",
                commitTime = System.currentTimeMillis(),
                scope = Scope("v10-customer"),
                events = listOf(
                    EventRecord(
                        "example.cart.CartItemAdded",
                        1,
                        """{"added":{"productId":"p1","quantity":1}}""",
                    ),
                ),
            ),
        )

        writer(checkpointStore = { checkpointStore }).writeAll(cart).written.assert().isEqualTo(1)
        store.rebuilds.table(cartType).assert().isNull()
        store.load(cartRef)!!.epoch.assert().isEqualTo(0)
    }

    @Test
    fun `a table another model claims and seals while a run writes is marked (#11482)`() = runTest {
        imported()
        val raced = object : SnapshotStore by store {
            override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome {
                val table = store.table(cartType)!!
                store.replace(cartType, table, table.claimed(2, table.accessSchema).finished()).assert().isTrue()
                return store.save(snapshot)
            }
        }

        writer(target = raced).writeAll(cart).written.assert().isEqualTo(1)

        store.rebuilds.table(cartType)!!.also {
            it.epoch.assert().isEqualTo(2)
            it.rebuilding.assert().isTrue()
        }
        pendingCarts(epoch = 2).assert().containsExactly(cartRef)
    }

    @Test
    fun `a run that loses the first claim to a node writes at the node's (#11482)`() = runTest {
        imported()
        val target = controlledBy(
            object : SnapshotRebuildStore by store {
                override suspend fun prepare(type: AggregateType) {
                    cartsClaimed(epoch = 4, rebuilding = true)
                }
            },
        )

        writer(target = target).writeAll(cart).written.assert().isEqualTo(1)

        store.load(cartRef)!!.epoch.assert().isEqualTo(4)
        pendingCarts(epoch = 4).assert().isEmpty()
    }

    @Test
    fun `a table that never stays as it was read stops the run, to be run again (#11482)`() = runTest {
        imported()
        val moving = controlledBy(
            object : SnapshotRebuildStore by store {
                override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable) = false
            },
        )
        val claiming = assertThrows<StorageBusyException> { writer(target = moving).writeAll(cart) }
        claiming.message!!.assert().contains("attempts to claim it: run snapshot again")
        retryable(claiming).assert().isTrue()

        // Claimed for another model, the table is to be marked instead: the checkpoint does not move past the page.
        cartsClaimed(epoch = 2, rebuilding = true, revision = 2)
        assertThrows<StorageBusyException> { writer(target = moving).writeAll(cart) }.message!!.assert()
            .contains("attempts to mark it rebuilding: run snapshot again")
        checkpoints.load().snapshotsOf(cart).assert().isNull()
    }

    @JsonIgnoreProperties("coupon")
    private data class CartItemAddedIgnoringCoupon(val added: CartItem)

    private fun cartModelWithRegionIgnoringCoupon(region: (CartState) -> String): AggregateModel<CartState> =
        aggregate<CartState>(NineXExample.CONTEXT, "cart") {
            access(AccessAttribute.single("region", String::class.java), region)
            initial { CartState(it.id) }
            evolve<CartItemAddedIgnoringCoupon>("example.cart.CartItemAdded") { items = items + it.added }
            evolve<CartQuantityChanged> { changed ->
                items = items.map { if (it.productId == changed.changed.productId) changed.changed else it }
            }
            evolve<CartItemRemoved> { removed -> items = items.filterNot { it.productId in removed.productIds } }
        }

    private fun regionPlan(): MigrationPlan {
        val manifestWithRegion = NineXExample.manifest.copyWith(
            contexts = NineXExample.manifest.contexts.map { ctx ->
                ctx.copyWith(
                    aggregates = ctx.aggregates.map { agg ->
                        if (agg.name == "cart") {
                            agg.copyWith(
                                access = listOf(
                                    AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING),
                                ),
                            )
                        } else {
                            agg
                        }
                    },
                )
            },
        )
        return MigrationPlan(NineXExample.map, manifestWithRegion)
    }

    private fun cartWithUnknownCoupon(): InMemoryNineXEventSource = InMemoryNineXEventSource(
        streams.map { stream ->
            if (stream.aggregate != cart || stream.version > 1) return@map stream
            val added = stream.events.single()
            stream.copy(
                events = listOf(added.copy(body = (added.body as ObjectNode).deepCopy().put("coupon", "C-1"))),
            )
        },
    )

    @Test
    fun `partial state with access attributes withholds snapshot access, stream stamps, and walk completion`() =
        runTest {
            val source = cartWithUnknownCoupon()
            val regionPlan = regionPlan()
            imported(source, regionPlan)
            val regionModel = NineXExample.cartModelWithRegion { "east" }
            val regionModels = MigrationModels(listOf(NineXExample.orderModel, regionModel))
            val partialWriter = writer(source, plan = regionPlan, models = regionModels)

            val done = listOf(partialWriter.writeAll(order), partialWriter.writeAll(cart))
            partialWriter.recordWalks(done)

            store.load(cartRef)!!.also {
                it.incomplete.assert().isTrue()
                it.access.assert().isEmpty()
            }
            log.read(cartRef).toList().forEach { it.access.assert().isNull() }
            log.accessWalks.walk(cartType)!!.schema.assert().isEqualTo(IMPORTING)

            // Once the field is explicitly named in @JsonIgnoreProperties and pending snapshots are resolved,
            // snapshots hold the derived region, streams are stamped, and the access walk completes.
            val resolvedModel = cartModelWithRegionIgnoringCoupon { "east" }
            val node = maintenance(modelList = listOf(NineXExample.orderModel, resolvedModel))
            node.prepare(standby = false).assert().isEmpty()
            node.maintain()
            node.stop()

            store.load(cartRef)!!.also {
                it.incomplete.assert().isFalse()
                it.access["region"].assert().isEqualTo("east")
            }
            val resolvedModels = MigrationModels(listOf(NineXExample.orderModel, resolvedModel))
            val resolvedWriter = writer(
                source,
                options = ImportOptions(restart = true),
                plan = regionPlan,
                models = resolvedModels,
            )
            val resolvedDone = listOf(resolvedWriter.writeAll(order), resolvedWriter.writeAll(cart))
            resolvedWriter.recordWalks(resolvedDone)

            val expectedStreamAccess = AccessValues.ofStream(mapOf("region" to "east"), store.load(cartRef)!!.scope)
            log.read(cartRef).toList().forEach { it.access.assert().isEqualTo(expectedStreamAccess) }
            log.accessWalks.walk(cartType)!!.also {
                it.completed.assert().isTrue()
                it.schema.assert().isEqualTo(AccessSchema.of(resolvedModel))
            }
        }

    @Test
    fun `a partial snapshot keeps the access attributes its last stream holds, and stamps no stream`() = runTest {
        val source = cartWithUnknownCoupon()
        val regionPlan = regionPlan()
        imported(source, regionPlan)
        // A node that reads the field stamped the history.
        val last = log.read(cartRef).toList().last()
        val held = AccessValues.ofStream(mapOf("region" to "west"), last.scope)
        val stamp = AccessStamp(cartRef, held, asOf = last.version, epoch = 0, from = 1, until = last.version + 1)
        log.accessWalks.stamp(stamp).assert().isEqualTo(last.version)
        val regionModels =
            MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModelWithRegion { "derived" }))

        writer(source, plan = regionPlan, models = regionModels).writeAll(cart).incomplete.assert().isEqualTo(1)

        store.load(cartRef)!!.also {
            it.incomplete.assert().isTrue()
            it.access["region"].assert().isEqualTo("west")
        }
        log.read(cartRef).toList().forEach {
            it.access.assert().isEqualTo(held)
            it.accessEpoch.assert().isEqualTo(0)
        }
    }

    @Test
    fun `the walk of a type with access attributes stays open while an earlier run left some pending`() = runTest {
        val source = cartWithUnknownCoupon()
        val regionPlan = regionPlan()
        imported(source, regionPlan)
        val regionModels = MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModelWithRegion { "east" }))
        val reported = mutableListOf<String>()
        fun regionWriter() = writer(source, plan = regionPlan, models = regionModels, report = reported::add)

        regionWriter().also { it.recordWalks(listOf(it.writeAll(order), it.writeAll(cart))) }
        reported.last { cartType.toString() in it }.assert().isEqualTo(
            "$cartType: its access walk is left open for the V10 nodes, as 1 of its snapshots were computed without " +
                "fields that no class of its model reads.",
        )

        // The next run catches up on nothing, so it computes no snapshot: the store still holds the pending one.
        reported.clear()
        regionWriter().also { next ->
            val done = listOf(next.writeAll(order), next.writeAll(cart))
            done.sumOf { it.incomplete }.assert().isEqualTo(0)
            next.recordWalks(done)
        }
        log.accessWalks.walk(cartType)!!.schema.assert().isEqualTo(IMPORTING)
        reported.filter { it.startsWith("WARNING ") }.assert().hasSize(1)
        reported.single { it.startsWith("WARNING ") }.assert()
            .contains(cartType.toString(), "pending", "rebuilding", "@Access")
        reported.last().assert().isEqualTo(
            "$cartType: its access walk is left open for the V10 nodes, as its snapshot table holds snapshots that a " +
                "rebuild is still to write again.",
        )
    }

    @Test
    fun `partial state without access attributes still stamps owner and space and completes the walk`() = runTest {
        val source = cartWithUnknownCoupon()
        imported(source)
        val partialWriter = writer(source)

        val done = listOf(partialWriter.writeAll(order), partialWriter.writeAll(cart))
        partialWriter.recordWalks(done)

        val snapshot = store.load(cartRef)!!
        snapshot.incomplete.assert().isTrue()
        val expected = AccessValues.ofStream(emptyMap(), snapshot.scope)
        log.read(cartRef).toList().forEach { it.access.assert().isEqualTo(expected) }
        log.accessWalks.walk(cartType)!!.also {
            it.completed.assert().isTrue()
            it.schema.assert().isEqualTo(AccessSchema.of(NineXExample.cartModel))
        }
    }
}
