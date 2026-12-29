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

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.ORDER
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.binding.orderModel
import me.ahoo.wow.runtime.binding.shopManifest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.sink.LostHistoryException
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.runtime.snapshot.SnapshotPlacement
import me.ahoo.wow.runtime.snapshot.SnapshotStoreRouter
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.sink.CommitMark
import me.ahoo.wow.spi.sink.MarkingSink
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * A snapshot store outside the log's database that outlives a restore of the log (#10329): the node checks the newest
 * snapshot of each target before it starts or activates from standby, and refuses to start until the table/index is
 * deleted and its generation raised.
 */
class RestoredSnapshotStoreTest {
    private val nodes = ArrayList<ServiceNode>()

    @AfterEach
    fun stop(): Unit = runBlocking { nodes.forEach { it.stop() } }

    private fun node(
        log: InMemoryEventLog,
        snapshots: SnapshotTargets,
        subscriptions: SubscriptionFactory = SubscriptionFactory.NONE,
        clock: Clock = Clock.systemUTC(),
    ): ServiceNode {
        val base = InMemoryBackends(PARTITIONS).backends(SHOP)
        val contextBackends = base.copyWith(log = log, snapshots = snapshots)
        return ServiceNode(
            SHOP_SERVICE,
            "node-${nodes.size + 1}",
            "node.internal:9090",
            listOf(orderModel(), cartModel()),
            shopManifest(),
            BackendFactory { contextBackends },
            LoopbackClusterChannel(),
            options = fastNodeOptions(),
            subscriptions = subscriptions,
            clock = clock,
        ).also { nodes += it }
    }

    private suspend fun ServiceNode.place(id: String, item: String = "apple") = gateway.execute(
        ServerCommandRequest(
            context = SHOP,
            aggregate = "order",
            command = "Place",
            body = CommandBody.of("""{"items":["$item"]}"""),
            caller = Caller(TENANT, Scope(ownerId = "alice")),
            aggregateId = id,
            wait = WaitPlan.SNAPSHOT,
        ),
    )

    private suspend fun ServiceNode.addCartItem(id: String) = gateway.execute(
        ServerCommandRequest(
            context = SHOP,
            aggregate = "cart",
            command = "AddItems",
            body = CommandBody.of("""{"items":["sku-1"]}"""),
            caller = Caller(TENANT, Scope(ownerId = "alice")),
            aggregateId = id,
            wait = WaitPlan.SNAPSHOT,
        ),
    )

    private fun primaryTargets(
        store: SnapshotStore,
        generation: Int = 1,
    ): SnapshotTargets = SnapshotTargets(
        default = "search",
        stores = mapOf("search" to store),
        placements = mapOf(ORDER to SnapshotPlacement("search", generation = generation)),
    )

    private fun copyTargets(
        primary: SnapshotStore,
        copy: SnapshotStore,
        copyGeneration: Int = 1,
    ): SnapshotTargets = SnapshotTargets(
        default = "primary",
        stores = mapOf("primary" to primary, "search" to copy),
        placements = mapOf(
            ORDER to SnapshotPlacement("primary", copy = "search", generation = 1, copyGeneration = copyGeneration),
        ),
    )

    private fun unsupported(delegate: InMemorySnapshotStore): SnapshotStore = object : SnapshotStore by delegate {
        override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by delegate.rebuilds {
            override suspend fun newest(type: AggregateType): SnapshotNewest = SnapshotNewest.Unsupported
        }
    }

    private fun unavailableNewest(delegate: InMemorySnapshotStore): SnapshotStore = object : SnapshotStore by delegate {
        override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by delegate.rebuilds {
            override suspend fun newest(type: AggregateType): SnapshotNewest =
                throw StorageUnavailableException("Search cluster temporarily unreachable.")
        }
    }

    @Test
    fun `a node refuses to start when a snapshot store is ahead of a restored log, naming store, type and both steps`(): Unit =
        runBlocking {
            val originalLog = InMemoryEventLog(PARTITIONS)
            val external = InMemorySnapshotStore()
            val first = node(originalLog, primaryTargets(external))
            first.start()
            first.place("o-1")
            first.place("o-2")
            eventually { external.load(ORDER.ref(TENANT, "o-2")) != null }
            first.stop()

            // Restore the log to an earlier backup holding only o-1 (o-2 is lost), keeping external snapshots intact.
            val restoredLog = InMemoryEventLog(PARTITIONS)
            originalLog.read(ORDER.ref(TENANT, "o-1"), 1, 1).toList().forEach { restoredLog.append(it) }

            val refused = assertThrows<SnapshotsAheadException> {
                node(restoredLog, primaryTargets(external)).start()
            }
            refused.message.assert()
                .contains("search")
                .contains(ORDER.toString())
                .contains("o-2")
                .contains("delete")
                .doesNotContain("is empty")
                .contains("wow.aggregates.[shop.order].snapshot.generation")
                .contains("from 1 to 2")

            // Raising generation alone while keeping the stale snapshots still refuses.
            assertThrows<SnapshotsAheadException> {
                node(restoredLog, primaryTargets(external, generation = 2)).start()
            }.message.assert().contains("from 2 to 3")

            // When the recorded table generation is higher than configured, the refusal recommends recorded + 1.
            val currentTable = checkNotNull(external.rebuilds.table(ORDER))
            external.rebuilds.replace(ORDER, currentTable, currentTable.renewed(3)).assert().isTrue()
            assertThrows<SnapshotsAheadException> {
                node(restoredLog, primaryTargets(external, generation = 1)).start()
            }.message.assert().contains("wow.aggregates.[shop.order].snapshot.generation from 3 to 4")

            // Deleting the snapshot store and raising generation lets the node start and backfill the restored state.
            val fresh = InMemorySnapshotStore()
            val recovered = node(restoredLog, primaryTargets(fresh, generation = 4))
            recovered.start()
            eventually { fresh.load(ORDER.ref(TENANT, "o-1")) != null }
            fresh.load(ORDER.ref(TENANT, "o-2")).assert().isNull()
        }

    @Test
    fun `a query copy ahead of a restored log refuses naming query snapshot generation and standby activation refuses too`(): Unit =
        runBlocking {
            val originalLog = InMemoryEventLog(PARTITIONS)
            val primary = InMemorySnapshotStore()
            val copy = InMemorySnapshotStore()
            val first = node(originalLog, copyTargets(unsupported(primary), copy))
            first.start()
            first.place("o-1")
            first.place("o-2")
            eventually { copy.load(ORDER.ref(TENANT, "o-2")) != null }
            first.stop()

            val restoredLog = InMemoryEventLog(PARTITIONS)
            originalLog.read(ORDER.ref(TENANT, "o-1"), 1, 1).toList().forEach { restoredLog.append(it) }

            val refused = assertThrows<SnapshotsAheadException> {
                node(restoredLog, copyTargets(unsupported(primary), copy)).start()
            }
            refused.message.assert()
                .contains("search")
                .contains(ORDER.toString())
                .contains("wow.aggregates.[shop.order].query.snapshot.generation")
                .contains("from 1 to 2")

            // Standby start succeeds; activation runs RestoredLogs and refuses before admitting commands.
            val standby = node(restoredLog, copyTargets(unsupported(primary), copy))
            standby.start(standby = true)
            assertThrows<SnapshotsAheadException> {
                standby.activate(by = "ops")
            }.message.assert().contains("wow.aggregates.[shop.order].query.snapshot.generation")
        }

    @Test
    fun `storage unavailability warns without blocking standby activation or cancelling sibling ahead checks`(): Unit =
        runBlocking {
            val originalLog = InMemoryEventLog(PARTITIONS)
            val aheadCopy = InMemorySnapshotStore()
            val first = node(originalLog, primaryTargets(aheadCopy))
            first.start()
            first.place("o-1")
            eventually { aheadCopy.load(ORDER.ref(TENANT, "o-1")) != null }
            first.stop()

            val emptyLog = InMemoryEventLog(PARTITIONS)

            // 1) Unavailable newest check alone warns and lets standby activation complete.
            val standby = node(emptyLog, primaryTargets(unavailableNewest(InMemorySnapshotStore())))
            standby.start(standby = true)
            standby.activate(by = "ops").activated.assert().isTrue()

            // 2) Unavailable newest check on primary does not cancel sibling ahead check on query copy.
            val mixedTargets = copyTargets(unavailableNewest(InMemorySnapshotStore()), aheadCopy)
            assertThrows<SnapshotsAheadException> {
                node(emptyLog, mixedTargets).start()
            }.message.assert().contains("search").contains(ORDER.toString())
        }

    @Test
    fun `a diverged commit at the same version refuses, and multiple ahead types and lost sinks are reported together`(): Unit =
        runBlocking {
            val originalLog = InMemoryEventLog(PARTITIONS)
            val external = InMemorySnapshotStore()
            val marks = ConcurrentHashMap<Int, CommitMark>()
            val markingSink = object : MarkingSink {
                override val remedy: String = "Clear the marking sink."
                override suspend fun mark(commit: CommitMark) {
                    marks[commit.position.partition] = commit
                }
                override suspend fun markIn(partition: Int): CommitMark? = marks[partition]
                override suspend fun write(records: List<StateEventRecord>) = Unit
            }
            val sinks = PublishedSinks(
                mapOf(SHOP to listOf(PublishedManifest("order", PublishedManifest.defaultTopic(SHOP, "order")))),
                "marking",
                masks = null,
            ) { _, _ -> markingSink }.factory

            val first = node(originalLog, primaryTargets(external), subscriptions = sinks)
            first.start()
            first.place("o-1")
            first.addCartItem("c-1")
            eventually {
                external.load(ORDER.ref(TENANT, "o-1")) != null &&
                    external.load(CART.ref(TENANT, "c-1")) != null &&
                    marks.isNotEmpty()
            }
            first.stop()

            // Diverged log: re-commits o-1 at v1 (different commitTime) and drops c-1 altogether.
            val divergedLog = InMemoryEventLog(PARTITIONS)
            val diverged = node(divergedLog, primaryTargets(InMemorySnapshotStore()))
            diverged.start()
            Thread.sleep(5L)
            diverged.place("o-1", item = "banana")
            diverged.stop()

            // Both ahead types reported together when no sink is registered.
            val snapshotsOnly = assertThrows<SnapshotsAheadException> {
                node(divergedLog, primaryTargets(external)).start()
            }
            snapshotsOnly.message.assert()
                .contains(ORDER.toString())
                .contains(CART.toString())

            // When both a marking sink and snapshot store are ahead, both are checked in one stop (suppressed).
            val both = assertThrows<LostHistoryException> {
                node(divergedLog, primaryTargets(external), subscriptions = sinks).start()
            }
            both.suppressed.filterIsInstance<SnapshotsAheadException>().single().message.assert()
                .contains(ORDER.toString())
                .contains(CART.toString())
        }

    @Test
    fun `aligned, lagging, empty and unsupported snapshot stores start cleanly, and router delegates newest`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(PARTITIONS)
            val snapshots = InMemorySnapshotStore()
            val first = node(log, primaryTargets(snapshots))
            first.start()
            first.place("o-1")
            eventually { snapshots.load(ORDER.ref(TENANT, "o-1")) != null }
            first.stop()

            // 1) Aligned store starts cleanly.
            val aligned = node(log, primaryTargets(snapshots))
            aligned.start()
            aligned.stop()

            val laggingLog = InMemoryEventLog(PARTITIONS)
            log.read(ORDER.ref(TENANT, "o-1"), 1, 1).toList().forEach { laggingLog.append(it) }
            val extra = node(
                laggingLog,
                primaryTargets(InMemorySnapshotStore()),
                clock = Clock.offset(Clock.systemUTC(), Duration.ofSeconds(10)),
            )
            extra.start()
            extra.place("o-2")
            extra.stop()

            // 2) Lagging store starts cleanly (o-1 is still in laggingLog and matches) and catches up o-2.
            val lagging = node(laggingLog, primaryTargets(snapshots))
            lagging.start()
            eventually { snapshots.load(ORDER.ref(TENANT, "o-2")) != null }
            lagging.stop()

            // 3) Empty store starts cleanly.
            val empty = node(laggingLog, primaryTargets(InMemorySnapshotStore()))
            empty.start()
            empty.stop()

            // 4) Apart unsupported store holding rows over an empty log refuses startup (wrong log URL / wiped log),
            //    while a co-located unsupported store or an apart store with an empty table starts cleanly.
            val emptyLogRefusal = assertThrows<SnapshotsAheadException> {
                node(InMemoryEventLog(PARTITIONS), primaryTargets(unsupported(snapshots))).start()
            }
            emptyLogRefusal.message.assert()
                .contains("search")
                .contains(ORDER.toString())
                .contains("delete")
                .contains("wow.aggregates.[shop.order].snapshot.generation")
            assertChecksLogStoreFirst(checkNotNull(emptyLogRefusal.message))
            val emptyApartNode = node(
                InMemoryEventLog(PARTITIONS),
                primaryTargets(unsupported(InMemorySnapshotStore())),
            )
            emptyApartNode.start()
            emptyApartNode.stop()
            val colocatedNode = node(
                InMemoryEventLog(PARTITIONS),
                SnapshotTargets.single(unsupported(snapshots)),
            )
            colocatedNode.start()
            colocatedNode.stop()

            // 5) SnapshotStoreRouter delegates newest(type) to the matching store (lagging caught up o-2).
            val otherStore = InMemorySnapshotStore()
            val router = SnapshotStoreRouter.of(otherStore, mapOf(ORDER to snapshots))
            (router.rebuilds.newest(ORDER) as SnapshotNewest.Found).snapshot.ref.assert()
                .isEqualTo(ORDER.ref(TENANT, "o-2"))
            router.rebuilds.newest(CART).assert().isEqualTo(SnapshotNewest.None)

            // 6) InMemorySnapshotStore returns None once its table is marked removed.
            val table = SnapshotTable.of(revision = 1, fill = SnapshotFill.SUBSCRIPTION, removed = true)
            snapshots.rebuilds.replace(ORDER, snapshots.rebuilds.table(ORDER), table).assert().isTrue()
            snapshots.rebuilds.newest(ORDER).assert().isEqualTo(SnapshotNewest.None)
        }

    /** A wrong log URL looks the same as a wiped log: [message] has it checked before anything is deleted. */
    private fun assertChecksLogStoreFirst(message: String) {
        val advice = message.indexOf("The event log of $ORDER is empty: before you delete any snapshot table or index")
        advice.assert().isGreaterThan(0)
        message.assert().contains("wow.log.store").contains("URL")
        message.indexOf("delete its snapshot table or index").assert().isGreaterThan(advice)
    }

    @Test
    fun `unreadable table record on ahead snapshot reports unknown recorded generation in startup refusal`(): Unit =
        runBlocking {
            val originalLog = InMemoryEventLog(PARTITIONS)
            val external = InMemorySnapshotStore()
            val first = node(originalLog, primaryTargets(external))
            first.start()
            first.place("o-1")
            eventually { external.load(ORDER.ref(TENANT, "o-1")) != null }
            first.stop()

            val unreadableTable = object : SnapshotStore by external {
                override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by external.rebuilds {
                    override suspend fun table(type: AggregateType): SnapshotTable? =
                        throw StorageUnavailableException("Metadata table temporarily unavailable.")
                }
            }
            val refused = assertThrows<SnapshotsAheadException> {
                node(InMemoryEventLog(PARTITIONS), primaryTargets(unreadableTable, generation = 1)).start()
            }
            refused.message.assert()
                .contains("search")
                .contains(ORDER.toString())
                .contains("wow.aggregates.[shop.order].snapshot.generation")
                .contains(StorageUnavailableException::class.java.name)
                .contains("The event log of $ORDER is empty")
        }

    private companion object {
        const val PARTITIONS = 2
    }
}
