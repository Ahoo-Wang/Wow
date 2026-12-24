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

package me.ahoo.wow.spring.boot

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.mongo.subscription.MongoLeaseStore
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.tck.MutableClock
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds

private data class LedgerState(val count: Int = 0)
private data class RecordEntry(val note: String = "")
private data class EntryRecorded(val note: String = "")

/** Shared containers for the real-backend version skew integration tests (#10495). */
private object VersionSkewDatabases {
    val dataSource: DataSource by lazy {
        val postgres = WowContainers.postgres
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = postgres.jdbcUrl
                username = postgres.username
                password = postgres.password
                maximumPoolSize = POOL_SIZE
            },
        ).also { PostgresLeaseStore(it).use(PostgresLeaseStore::createSchema) }
    }

    val client: MongoClient by lazy {
        MongoClients.create(WowContainers.mongo.replicaSetUrl)
            .also { MongoLeaseStore(it, DATABASE).createSchema() }
    }

    const val DATABASE = "wow_version_skew"
    private const val POOL_SIZE = 16
}

/**
 * Startup version compatibility checks (#10495) against a real [LeaseStore] backend: refuses two minors apart in both
 * directions (leaving no member record or lease), starts once an expired incompatible record passes `member-ttl`, and
 * starts beside an adjacent minor.
 */
abstract class VersionSkewSpec {
    protected abstract fun leaseStore(clock: Clock, wowVersion: String?): LeaseStore

    protected open fun closeStore(store: LeaseStore) {
        (store as? AutoCloseable)?.close()
    }

    @Test
    fun `refuses two minors apart in both directions and leaves no member record or lease`(): Unit = runBlocking {
        val service = "skew-${UUID.randomUUID().toString().take(8)}"
        val clock = Clock.systemUTC()
        val liveStore = leaseStore(clock, "10.0.2")
        val refusedStore = leaseStore(clock, "10.2.0")
        val channel = LoopbackClusterChannel()
        val live = node(service, "node-10-0", liveStore, channel, clock, "10.0.2")
        val refused = node(service, "node-10-2", refusedStore, channel, clock, "10.2.0")
        try {
            live.start()
            val failure = assertThrows<IllegalStateException> { refused.start() }
            failure.message.assert()
                .contains("node-10-0")
                .contains("10.0.2")
                .contains("10.2.0")
                .contains("wow.cluster.member-ttl")
            refused.state.assert().isEqualTo(ServiceNode.State.STOPPED)
            liveStore.members(service).map { it.node }.assert().containsExactly("node-10-0")
            liveStore.owners(LeaseGroup.of(service, CONTEXT)).map { it.owner }.distinct().assert()
                .containsExactly("node-10-0")
        } finally {
            refused.stop()
            live.stop()
            closeStore(refusedStore)
            closeStore(liveStore)
        }

        val reverseService = "skew-rev-${UUID.randomUUID().toString().take(8)}"
        val newerStore = leaseStore(clock, "10.2.0")
        val olderStore = leaseStore(clock, "10.0.0")
        val reverseChannel = LoopbackClusterChannel()
        val newer = node(reverseService, "node-new", newerStore, reverseChannel, clock, "10.2.0")
        val older = node(reverseService, "node-old", olderStore, reverseChannel, clock, "10.0.0")
        try {
            newer.start()
            assertThrows<IllegalStateException> { older.start() }
                .message.assert().contains("node-new").contains("10.2.0").contains("10.0.0")
            newerStore.members(reverseService).map { it.node }.assert().containsExactly("node-new")
        } finally {
            older.stop()
            newer.stop()
            closeStore(olderStore)
            closeStore(newerStore)
        }
    }

    @Test
    fun `starts once a killed incompatible member expires past member-ttl`(): Unit = runBlocking {
        val service = "skew-ttl-${UUID.randomUUID().toString().take(8)}"
        val clock = MutableClock(Instant.parse("2026-12-24T00:00:00Z").toEpochMilli())
        val ttl = fastNodeOptions().cluster.memberTtl
        val killedStore = leaseStore(clock, "10.0.0")
        val startingStore = leaseStore(clock, "10.2.0")
        val retryStore = leaseStore(clock, "10.2.0")
        val channel = LoopbackClusterChannel()
        val firstTry = node(service, "node-new-1", startingStore, channel, clock, "10.2.0")
        val secondTry = node(service, "node-new-2", retryStore, channel, clock, "10.2.0")
        try {
            killedStore.heartbeat(service, "node-killed", "node-killed.internal:9090", ttl, setOf(CONTEXT))
            assertThrows<IllegalStateException> { firstTry.start() }
                .message.assert().contains("node-killed").contains("10.0.0")

            clock.advance(ttl + 1.seconds)

            secondTry.start()
            secondTry.isReady.assert().isTrue()
            retryStore.members(service).map { it.node }.assert().containsExactly("node-new-2")
        } finally {
            firstTry.stop()
            secondTry.stop()
            closeStore(retryStore)
            closeStore(startingStore)
            closeStore(killedStore)
        }
    }

    @Test
    fun `adjacent minor versions start beside each other`(): Unit = runBlocking {
        val service = "skew-ok-${UUID.randomUUID().toString().take(8)}"
        val clock = Clock.systemUTC()
        val storeA = leaseStore(clock, "10.0.0")
        val storeB = leaseStore(clock, "10.1.0")
        val channel = LoopbackClusterChannel()
        val nodeA = node(service, "node-10-0", storeA, channel, clock, "10.0.0")
        val nodeB = node(service, "node-10-1", storeB, channel, clock, "10.1.0")
        try {
            nodeA.start()
            nodeB.start()
            nodeB.isReady.assert().isTrue()
            storeA.members(service).map { it.node }.assert().containsExactlyInAnyOrder("node-10-0", "node-10-1")
        } finally {
            nodeB.stop()
            nodeA.stop()
            closeStore(storeB)
            closeStore(storeA)
        }
    }

    private fun node(
        service: String,
        name: String,
        leases: LeaseStore,
        channel: LoopbackClusterChannel,
        clock: Clock,
        wowVersion: String?,
    ): ServiceNode {
        val manifest = manifestOf(service)
        val model = aggregate<LedgerState>(CONTEXT, "ledger") {
            initial { LedgerState() }
            decide<RecordEntry>(Creation.ALLOWED) { _, body -> Decision.events(EntryRecorded(body.note)) }
            evolve<EntryRecorded> { copy(count = count + 1) }
        }
        val backends = BackendFactory {
            ContextBackends(
                log = InMemoryEventLog(PARTITIONS),
                checkpoints = InMemoryCheckpointStore(),
                leases = leases,
                ledger = InMemoryFailureLedger(),
                snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
                reservations = InMemoryReservationStore(),
            )
        }
        return ServiceNode(
            service,
            name,
            "$name.internal:9090",
            listOf(model),
            manifest,
            backends,
            channel,
            options = fastNodeOptions(),
            clock = clock,
            contracts = ContractDirectory(manifest),
            wowVersion = wowVersion,
        ).also { channel.bind(it.address, it.forwardHandler) }
    }

    private fun manifestOf(service: String): Manifest = Manifest(
        service = ServiceInfo(service),
        contexts = listOf(
            ContextManifest(
                name = CONTEXT,
                aggregates = listOf(
                    AggregateManifest(
                        name = "ledger",
                        state = StateManifest(Manifest.schemaRef("LedgerState")),
                        commands = listOf(
                            CommandManifest(
                                name = "RecordEntry",
                                schema = Manifest.schemaRef("RecordEntry"),
                                creation = Creation.ALLOWED,
                            ),
                        ) + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle(CONTEXT, "ledger", it) },
                        events = listOf(
                            EventManifest(
                                name = "EntryRecorded",
                                schema = Manifest.schemaRef("EntryRecorded"),
                            ),
                        ),
                    ),
                ),
            ),
        ),
    )

    private companion object {
        const val CONTEXT = "skew"
        const val PARTITIONS = 4
    }
}

/** [VersionSkewSpec] on a real PostgreSQL container's [PostgresLeaseStore]. */
class PostgresVersionSkewTest : VersionSkewSpec() {
    override fun leaseStore(clock: Clock, wowVersion: String?): LeaseStore =
        PostgresLeaseStore(VersionSkewDatabases.dataSource, clock, wowVersion = wowVersion)
}

/** [VersionSkewSpec] on a real MongoDB container's [MongoLeaseStore]. */
class MongoVersionSkewTest : VersionSkewSpec() {
    override fun leaseStore(clock: Clock, wowVersion: String?): LeaseStore =
        MongoLeaseStore(VersionSkewDatabases.client, VersionSkewDatabases.DATABASE, clock, wowVersion = wowVersion)
}
