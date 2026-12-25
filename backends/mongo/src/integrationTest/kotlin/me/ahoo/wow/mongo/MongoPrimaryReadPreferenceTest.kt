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

package me.ahoo.wow.mongo

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.MongoTimeoutException
import com.mongodb.ReadPreference
import com.mongodb.WriteConcern
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.connection.ClusterConnectionMode
import com.mongodb.connection.ClusterType
import com.mongodb.event.CommandListener
import com.mongodb.event.CommandStartedEvent
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.ledger.MongoFailureLedger
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.query.MongoSnapshotQueryStorage
import me.ahoo.wow.mongo.reservation.MongoReservationStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.subscription.MongoCheckpointStore
import me.ahoo.wow.mongo.subscription.MongoLeaseStore
import me.ahoo.wow.mongo.timer.MongoTimerStore
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * End-to-end verification of the primary read preference (#5641) over a non-direct replica-set connection (#8909):
 * unlike a direct connection where the driver overrides `primary` with `primaryPreferred`, a non-direct replica-set
 * connection enforces read preferences on both the wire (`$readPreference`) and server selection.
 */
class MongoPrimaryReadPreferenceTest {
    private data class CommandRecord(val name: String, val collection: String?, val readPreferenceMode: String?)

    private fun recordingListener(records: ConcurrentLinkedQueue<CommandRecord>) = object : CommandListener {
        override fun commandStarted(event: CommandStartedEvent) {
            val command = event.command
            val target = command[event.commandName]
            val mode = command.getDocument("\$readPreference", null)?.getString("mode")?.value
            records += CommandRecord(
                event.commandName,
                target?.takeIf { it.isString }?.asString()?.value,
                mode,
            )
        }
    }

    private fun eventLog(client: MongoClient, context: String, type: AggregateType, partitions: Int): MongoEventLog =
        MongoEventLog(
            client,
            MongoLogFixture.DATABASE,
            context,
            partitions = partitions,
            options = MongoEventLogOptions(sharding = MongoSharding.NONE),
        ).also {
            it.createSchema()
            it.createCollection(type.name)
        }

    private fun sampleStream(context: String, ref: AggregateRef, total: Int) = EventStreamRecord(
        ref = ref,
        version = 1,
        commandId = "c-1",
        requestId = "r-1",
        commandType = "$context.Create",
        commitTime = 1L,
        events = listOf(EventRecord("$context.Created", 1, """{"total":$total}""")),
        scope = Scope.NONE,
    )

    private fun sampleSnapshot(ref: AggregateRef, total: Int) = SnapshotRecord.of(
        ref = ref,
        version = 1,
        schemaFingerprint = "v1",
        state = """{"total":$total}""",
        firstEventTime = 1L,
        lastEventTime = 1L,
    )

    @Test
    fun `stores read the primary on a non-direct replica set even when the client defaults to secondaryPreferred`():
        Unit = runBlocking {
        val url = WowContainers.mongoReplicaSetUrl
        url.assert().contains("replicaSet=").doesNotContain("directConnection=true")

        val sent = ConcurrentLinkedQueue<CommandRecord>()
        val settings = MongoClientSettings.builder()
            .applyConnectionString(ConnectionString(url))
            .readPreference(ReadPreference.secondaryPreferred())
            .writeConcern(WriteConcern.W1)
            .addCommandListener(recordingListener(sent))
            .build()

        MongoClients.create(settings).use { client ->
            val database = MongoLogFixture.DATABASE
            val context = MongoLogFixture.newContext("primary_rp")
            val type = AggregateType(context, "order")
            val ref = type.ref("t1", "o-1")

            verifyRawSecondaryPreferred(client, database, context, sent)
            exerciseAllStoresOnPrimary(client, database, context, type, ref, sent)
            verifyQueryStorageUsesConfiguredReadPreference(client, database, context, type, sent)
        }
    }

    private fun verifyRawSecondaryPreferred(
        client: MongoClient,
        database: String,
        context: String,
        sent: ConcurrentLinkedQueue<CommandRecord>,
    ) {
        val rawCollection = "raw_rp_probe_$context"
        client.getDatabase(database).getCollection(rawCollection).insertOne(Document("_id", "probe"))
        sent.clear()
        client.getDatabase(database).getCollection(rawCollection).find().first()
        client.clusterDescription.type.assert().isEqualTo(ClusterType.REPLICA_SET)
        client.clusterDescription.connectionMode.assert().isEqualTo(ClusterConnectionMode.MULTIPLE)
        sent.filter { it.name == "find" && it.collection == rawCollection }
            .map { it.readPreferenceMode }
            .assert().containsExactly("secondaryPreferred")
    }

    private suspend fun exerciseAllStoresOnPrimary(
        client: MongoClient,
        database: String,
        context: String,
        type: AggregateType,
        ref: AggregateRef,
        sent: ConcurrentLinkedQueue<CommandRecord>,
    ) {
        val log = eventLog(client, context, type, partitions = 4)
        val snapshots = MongoSnapshotStore(client, database, context, sharding = MongoSharding.NONE)
        val checkpoints = MongoCheckpointStore(client, database).also { it.createSchema() }
        val leases = MongoLeaseStore(client, database).also { it.createSchema() }
        val reservations = MongoReservationStore(client, database).also { it.createSchema() }
        val timers = MongoTimerStore(client, database, context, partitions = 4).also { it.createSchema() }
        val ledger = MongoFailureLedger(client, database).also { it.createSchema() }

        log.append(sampleStream(context, ref, total = 10))
        snapshots.save(sampleSnapshot(ref, total = 10))
        val group = CheckpointGroup.of(LeaseGroup.of("svc", context))
        checkpoints.saveAll(group, listOf(Checkpoint.of("sub", 0, 1L)))
        leases.heartbeat("svc", "node-1", "http://127.0.0.1:8080", 30.seconds)
        val scope = ReservationScope(type, "t1", "code")
        reservations.reserve(scope, scope.digestOf("SKU-1"), ref, ReservationAttempt.of("a-1", "r-1", 1), 30.seconds)

        sent.clear()
        log.read(ref).toList().size.assert().isEqualTo(1)
        snapshots.load(ref).assert().isNotNull()
        checkpoints.loadCheckpoint(group, "sub", 0)?.position.assert().isEqualTo(1L)
        checkpoints.services(context).assert().contains("svc")
        leases.members("svc").size.assert().isGreaterThanOrEqualTo(1)
        reservations.find(scope, scope.digestOf("SKU-1")).assert().isNotNull()
        timers.due(setOf(0), 100L, 10).assert().isEmpty()
        ledger.count(SubscriptionId.of(context, "sub"), max = 10).assert().isZero()

        val storeReads = sent.filter { it.name in setOf("find", "aggregate", "count", "distinct") }
        storeReads.isNotEmpty().assert().isTrue()
        storeReads.forEach { record ->
            record.readPreferenceMode.assert()
                .isNotEqualTo("secondaryPreferred")
                .isNotEqualTo("secondary")
        }
    }

    private fun verifyQueryStorageUsesConfiguredReadPreference(
        client: MongoClient,
        database: String,
        context: String,
        type: AggregateType,
        sent: ConcurrentLinkedQueue<CommandRecord>,
    ) {
        val queryStorage = MongoSnapshotQueryStorage(
            client,
            database,
            context,
            readPreference = ReadPreference.secondaryPreferred(),
        )
        sent.clear()
        queryStorage.collectionOf(type).find().first()
        sent.filter { it.name == "find" }
            .map { it.readPreferenceMode }
            .assert().containsExactly("secondaryPreferred")
    }

    @Test
    fun `stores succeed on a primary-only non-direct replica set even when the client requires secondary reads`():
        Unit = runBlocking {
        val settings = MongoClientSettings.builder()
            .applyConnectionString(ConnectionString(WowContainers.mongoReplicaSetUrl))
            .readPreference(ReadPreference.secondary())
            .applyToClusterSettings { it.serverSelectionTimeout(1, TimeUnit.SECONDS) }
            .build()

        MongoClients.create(settings).use { client ->
            val database = MongoLogFixture.DATABASE
            val context = MongoLogFixture.newContext("strict_secondary")
            val type = AggregateType(context, "order")
            val ref = type.ref("t1", "o-1")

            // Force SDAM topology discovery on the primary before checking whether the replica set has secondaries:
            // reading clusterDescription immediately after MongoClients.create() races ahead of discovery on a
            // multi-node replica set and falsely reports no secondaries.
            val hello = client.getDatabase("admin")
                .withReadPreference(ReadPreference.primary())
                .runCommand(Document("hello", 1))
            val hasSecondary = hello.getList("hosts", String::class.java).orEmpty().size > 1 ||
                client.clusterDescription.serverDescriptions.any { it.isSecondary }
            if (!hasSecondary) {
                assertThrows<MongoTimeoutException> {
                    client.getDatabase(database).getCollection("raw_secondary_probe_$context").find().first()
                }
            }

            val log = eventLog(client, context, type, partitions = 2)
            val snapshots = MongoSnapshotStore(client, database, context, sharding = MongoSharding.NONE)
            val checkpoints = MongoCheckpointStore(client, database).also { it.createSchema() }
            val reservations = MongoReservationStore(client, database).also { it.createSchema() }

            log.append(sampleStream(context, ref, total = 5))
            log.read(ref).toList().size.assert().isEqualTo(1)
            snapshots.save(sampleSnapshot(ref, total = 5))
            checkNotNull(snapshots.load(ref)).version.assert().isEqualTo(1)
            val group = CheckpointGroup.of(LeaseGroup.of("svc", context))
            checkpoints.saveAll(group, listOf(Checkpoint.of("sub", 0, 1L)))
            checkpoints.loadCheckpoint(group, "sub", 0)?.position.assert().isEqualTo(1L)
            checkpoints.services(context).assert().contains("svc")
            val scope = ReservationScope(type, "t1", "code")
            reservations.reserve(
                scope,
                scope.digestOf("SKU-2"),
                ref,
                ReservationAttempt.of("a-2", "r-1", 1),
                30.seconds
            )
            reservations.find(scope, scope.digestOf("SKU-2")).assert().isNotNull()
        }
    }
}
