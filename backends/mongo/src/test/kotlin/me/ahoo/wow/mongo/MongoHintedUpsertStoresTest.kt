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

import com.mongodb.MongoBulkWriteException
import com.mongodb.MongoClientSettings
import com.mongodb.MongoException
import com.mongodb.MongoNamespace
import com.mongodb.ServerAddress
import com.mongodb.bulk.BulkWriteError
import com.mongodb.bulk.BulkWriteResult
import com.mongodb.bulk.WriteConcernError
import com.mongodb.client.FindIterable
import com.mongodb.client.ListIndexesIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.UpdateOneModel
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.WriteModel
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.mongo.ledger.MongoFailureLedger
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.subscription.MongoCheckpointStore
import me.ahoo.wow.mongo.subscription.MongoLeaseStore
import me.ahoo.wow.mongo.timer.MongoTimerStore
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import org.bson.BsonDocument
import org.bson.BsonObjectId
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that each conditional-upsert store passes its unique index name as `hintString` and translates a refused
 * hint into an [IllegalStateException] naming the key (#8171), and that snapshot rewrite refuses code 17420 (#9191).
 */
class MongoHintedUpsertStoresTest {
    private val duplicateKey = MongoException(11000, "E11000 duplicate key error")
    private val hintRefused = MongoException(
        MongoFailures.BAD_VALUE,
        "hint provided does not correspond to an existing index",
    )

    private fun mockCollection(name: String): MongoCollection<Document> {
        val collection = mockk<MongoCollection<Document>>(relaxed = true)
        every { collection.namespace } returns MongoNamespace("wow", name)
        every { collection.withReadConcern(any()) } returns collection
        every { collection.withReadPreference(any()) } returns collection
        every { collection.withWriteConcern(any()) } returns collection
        every { collection.withTimeout(any(), any()) } returns collection
        every { collection.createIndex(any(), any<IndexOptions>()) } returns "ok"
        return collection
    }

    private fun mockClient(collections: Map<String, MongoCollection<Document>>): MongoClient {
        val database = mockk<MongoDatabase>(relaxed = true)
        every { database.name } returns "wow"
        every { database.codecRegistry } returns MongoClientSettings.getDefaultCodecRegistry()
        every { database.withCodecRegistry(any()) } returns database
        every { database.withReadConcern(any()) } returns database
        every { database.withReadPreference(any()) } returns database
        every { database.withWriteConcern(any()) } returns database
        every { database.withTimeout(any(), any()) } returns database
        collections.forEach { (name, collection) ->
            every { database.getCollection(name) } returns collection
        }
        val client = mockk<MongoClient>()
        every { client.getDatabase("wow") } returns database
        return client
    }

    @Test
    fun `checkpoint store hints save, saveAll and recordIncarnation including duplicate-key retry`(): Unit = runBlocking {
        val checkpoints = mockCollection("wow_checkpoint")
        val incarnations = mockCollection("wow_topic_incarnation")
        val saveOptions = mutableListOf<UpdateOptions>()
        every { checkpoints.updateOne(any<Bson>(), any<Bson>(), capture(saveOptions)) } throws
            duplicateKey andThen UpdateResult.acknowledged(1, 1, null)
        val bulkModels = mutableListOf<List<WriteModel<Document>>>()
        val dupBulk = MongoBulkWriteException(
            BulkWriteResult.unacknowledged(),
            listOf(BulkWriteError(11000, "E11000 duplicate key error", BsonDocument(), 0)),
            null,
            ServerAddress(),
            emptySet(),
        )
        every { checkpoints.bulkWrite(capture(bulkModels), any<BulkWriteOptions>()) } throws
            dupBulk andThen BulkWriteResult.unacknowledged()
        val incarnationOptions = slot<UpdateOptions>()
        every { incarnations.updateOne(any<Bson>(), any<Bson>(), capture(incarnationOptions)) } returns
            UpdateResult.acknowledged(0, 0, BsonObjectId())

        val store = MongoCheckpointStore(
            mockClient(
                mapOf(
                    "wow_checkpoint" to checkpoints,
                    "wow_topic_incarnation" to incarnations,
                ),
            ),
            "wow",
            ddl = Ddl.VALIDATE,
            dispatcher = Dispatchers.Unconfined,
        )
        val group = LeaseGroup.of("svc", "group")
        val cpGroup = CheckpointGroup.of(group)

        // save retries without upsert on duplicate key, keeping the checkpoint_key hint on both attempts.
        store.save(cpGroup, "sub", 0, 5L)
        saveOptions.map { it.isUpsert to it.hintString }
            .assert().containsExactly(true to "checkpoint_key", false to "checkpoint_key")

        // saveAll retries duplicate-key entries without upsert, keeping the checkpoint_key hint on both batches.
        store.saveAll(cpGroup, listOf(Checkpoint.of("sub", 0, 6L)))
        bulkModels.map { (it.single() as UpdateOneModel<Document>).options.let { o -> o.isUpsert to o.hintString } }
            .assert().containsExactly(true to "checkpoint_key", false to "checkpoint_key")

        store.recordIncarnation(group, "inc-1", 10L)
        incarnationOptions.captured.hintString.assert().isEqualTo("topic_incarnation_key")
    }

    @Test
    fun `checkpoint store saveAll rethrows writeConcernError and translates refused hint`(): Unit = runBlocking {
        val checkpoints = mockCollection("wow_checkpoint")
        val incarnations = mockCollection("wow_topic_incarnation")
        val store = MongoCheckpointStore(
            mockClient(
                mapOf(
                    "wow_checkpoint" to checkpoints,
                    "wow_topic_incarnation" to incarnations,
                ),
            ),
            "wow",
            ddl = Ddl.VALIDATE,
            dispatcher = Dispatchers.Unconfined,
        )
        val cpGroup = CheckpointGroup.of(LeaseGroup.of("svc", "group"))

        val wcBulk = MongoBulkWriteException(
            BulkWriteResult.unacknowledged(),
            listOf(BulkWriteError(11000, "E11000 duplicate key error", BsonDocument(), 0)),
            WriteConcernError(64, "WriteConcernFailed", "wtimeout", BsonDocument()),
            ServerAddress(),
            emptySet(),
        )
        every { checkpoints.bulkWrite(any<List<WriteModel<Document>>>(), any<BulkWriteOptions>()) } throws wcBulk
        assertThrows<MongoBulkWriteException> {
            runBlocking { store.saveAll(cpGroup, listOf(Checkpoint.of("sub", 0, 7L))) }
        }

        val bulkRefused = MongoBulkWriteException(
            BulkWriteResult.unacknowledged(),
            listOf(BulkWriteError(MongoFailures.BAD_VALUE, checkNotNull(hintRefused.message), BsonDocument(), 0)),
            null,
            ServerAddress(),
            emptySet(),
        )
        every { checkpoints.bulkWrite(any<List<WriteModel<Document>>>(), any<BulkWriteOptions>()) } throws bulkRefused
        assertThrows<IllegalStateException> {
            runBlocking { store.saveAll(cpGroup, listOf(Checkpoint.of("sub", 0, 7L))) }
        }.message.assert().contains("checkpoint_key")
    }

    @Test
    fun `failure ledger hints park with ledger_key across insert, replace and refused paths`(): Unit = runBlocking {
        val ledger = mockCollection("wow_failure_ledger")
        val options = mutableListOf<UpdateOptions>()
        every { ledger.updateOne(any<Bson>(), any<List<Bson>>(), capture(options)) } returns
            UpdateResult.acknowledged(0, 0, BsonObjectId()) andThenThrows
            duplicateKey andThen
            UpdateResult.acknowledged(1, 1, null) andThenThrows
            duplicateKey andThen
            UpdateResult.acknowledged(0, 0, null)

        val store = MongoFailureLedger(
            mockClient(mapOf("wow_failure_ledger" to ledger)),
            "wow",
            ddl = Ddl.VALIDATE,
            dispatcher = Dispatchers.Unconfined,
        )
        val entry = ParkedAggregate(
            SubscriptionId("ctx", "sub"),
            AggregateType("ctx", "order").ref("t", "a"),
            0,
            1,
            "boom",
            10L,
        )
        store.park(entry).assert().isTrue()
        store.park(entry).assert().isTrue()
        store.park(entry).assert().isFalse()
        options.map { it.hintString }.assert().containsOnly("ledger_key")

        every { ledger.updateOne(any<Bson>(), any<List<Bson>>(), any<UpdateOptions>()) } throws hintRefused
        assertThrows<IllegalStateException> { runBlocking { store.park(entry) } }
            .message.assert().contains("ledger_key")
    }

    @Test
    fun `lease store hints acquire with lease_key and heartbeat with member_key across retry branches`(): Unit =
        runBlocking {
            val leases = mockCollection("wow_lease")
            val members = mockCollection("wow_lease_member")
            val leaseDoc = Document("service", "svc")
                .append("lease_group", "group")
                .append("partition", 0)
                .append("owner", "node-1")
                .append("epoch", 1L)
                .append("expires_at", 10_000L)
            val acquireOptions = mutableListOf<FindOneAndUpdateOptions>()
            every { leases.findOneAndUpdate(any<Bson>(), any<List<Bson>>(), capture(acquireOptions)) } throws
                duplicateKey andThen leaseDoc andThenThrows duplicateKey andThen null
            val heartbeatOptions = mutableListOf<UpdateOptions>()
            every { members.updateOne(any<Bson>(), any<Bson>(), capture(heartbeatOptions)) } throws
                duplicateKey andThen UpdateResult.acknowledged(1, 1, null) andThen
                UpdateResult.acknowledged(0, 0, BsonObjectId())

            val store = MongoLeaseStore(
                mockClient(
                    mapOf(
                        "wow_lease" to leases,
                        "wow_lease_member" to members,
                    ),
                ),
                "wow",
                ddl = Ddl.VALIDATE,
                dispatcher = Dispatchers.Unconfined,
            )
            store.acquire(LeaseGroup.of("svc", "group"), 0, "node-1", 30.seconds).assert().isNotNull()
            store.acquire(LeaseGroup.of("svc", "group"), 0, "node-1", 30.seconds).assert().isNull()
            acquireOptions.map { it.hintString }.assert().containsOnly("lease_key")

            val versioned = MongoLeaseStore(
                mockClient(mapOf("wow_lease" to leases, "wow_lease_member" to members)),
                "wow",
                ddl = Ddl.VALIDATE,
                dispatcher = Dispatchers.Unconfined,
                wowVersion = "10.0.0",
            )
            store.heartbeat("svc", "node-1", "http://node-1", 30.seconds, setOf("group"), "m")
            versioned.heartbeat("svc", "node-1", "http://node-1", 30.seconds, setOf("group"), "m")
            heartbeatOptions.map { it.hintString }.assert().containsOnly("member_key")

            every { members.updateOne(any<Bson>(), any<Bson>(), any<UpdateOptions>()) } throws hintRefused
            assertThrows<IllegalStateException> {
                runBlocking { store.heartbeat("svc", "node-1", "http://node-1", 30.seconds, setOf("group"), "m") }
            }.message.assert().contains("member_key")
        }

    @Test
    fun `timer store hints put with timer_key across insert, replace and refused paths`(): Unit = runBlocking {
        val timers = mockCollection("wow_timer__ctx__order")
        val timerKeyDoc = Document(
            "key",
            Document("partition", 1).append("aggregate.tenant_id", 1).append("aggregate.id", 1).append("key", 1),
        )
            .append("name", "timer_key")
            .append("unique", true)
        val indexListing = mockk<ListIndexesIterable<Document>>()
        every { indexListing.into(any<ArrayList<Document>>()) } answers {
            firstArg<ArrayList<Document>>().apply { add(timerKeyDoc) }
        }
        every { timers.listIndexes() } returns indexListing
        val registry = mockCollection("wow_timer_aggregate")
        val registryFind = mockk<FindIterable<Document>>()
        every { registry.find(any<Bson>()) } returns registryFind
        every { registryFind.first() } returns Document("_id", "wow_timer__ctx__order")
            .append("context", "ctx")
            .append("aggregate", "order")
        val options = mutableListOf<UpdateOptions>()
        every { timers.updateOne(any<Bson>(), any<Bson>(), capture(options)) } returns
            UpdateResult.acknowledged(0, 0, BsonObjectId()) andThenThrows
            duplicateKey andThen
            UpdateResult.acknowledged(1, 1, null) andThenThrows
            duplicateKey andThen
            UpdateResult.acknowledged(0, 0, null)

        val format = mockCollection(MongoFormat.COLLECTION)
        val formatFind = mockk<FindIterable<Document>>()
        every { format.find(any<Bson>()) } returns formatFind
        every { formatFind.first() } returns null
        val store = MongoTimerStore(
            mockClient(
                mapOf(
                    "wow_timer__ctx__order" to timers,
                    "wow_timer_aggregate" to registry,
                    MongoFormat.COLLECTION to format,
                ),
            ),
            "wow",
            "ctx",
            partitions = 1,
            ddl = Ddl.NONE,
            dispatcher = Dispatchers.Unconfined,
            sharding = MongoSharding.NONE,
        )
        val timer = timerOf(AggregateType("ctx", "order").ref("t", "a"))
        store.put(timer).assert().isTrue()
        store.put(timer).assert().isTrue()
        store.put(timer).assert().isFalse()
        options.map { it.hintString }.assert().containsOnly("timer_key")

        every { timers.updateOne(any<Bson>(), any<Bson>(), any<UpdateOptions>()) } throws hintRefused
        assertThrows<IllegalStateException> { runBlocking { store.put(timer) } }
            .message.assert().contains("timer_key")
    }

    @Test
    fun `snapshot store rewrite refuses upsert size error 17420 as StorageRefusedException`(): Unit = runBlocking {
        val snapshots = mockCollection("wow_snapshot__ctx__order")
        val tables = mockCollection("wow_snapshot_table")
        val tablesFind = mockk<FindIterable<Document>>()
        every { tables.find(any<Bson>()) } returns tablesFind
        every { tablesFind.first() } returns null
        val format = mockCollection(MongoFormat.COLLECTION)
        val formatFind = mockk<FindIterable<Document>>()
        every { format.find(any<Bson>()) } returns formatFind
        every { formatFind.first() } returns null
        val upsertTooLarge = MongoException(
            MongoFailures.UPSERT_TOO_LARGE,
            "Document to upsert is larger than 16777216",
        )
        every { snapshots.findOneAndUpdate(any<Bson>(), any<Bson>(), any<FindOneAndUpdateOptions>()) } returns
            Document() andThenThrows upsertTooLarge

        val store = MongoSnapshotStore(
            mockClient(
                mapOf(
                    "wow_snapshot__ctx__order" to snapshots,
                    "wow_snapshot_table" to tables,
                    MongoFormat.COLLECTION to format,
                ),
            ),
            "wow",
            "ctx",
            ddl = Ddl.NONE,
            dispatcher = Dispatchers.Unconfined,
            sharding = MongoSharding.NONE,
        )
        val record = SnapshotRecord(
            ref = AggregateType("ctx", "order").ref("t", "a"),
            version = 1,
            schemaFingerprint = "fp",
            state = "{}",
            firstEventTime = 1L,
            lastEventTime = 1L,
        )
        store.rewrite(record).assert().isTrue()
        assertThrows<StorageRefusedException> { runBlocking { store.rewrite(record) } }
            .cause.assert().isSameAs(upsertTooLarge)
    }

    private fun timerOf(owner: me.ahoo.wow.api.aggregate.AggregateRef) = Timer(
        id = "t-1",
        owner = owner,
        key = "k-1",
        partition = 0,
        version = 1,
        rule = ScheduleRule.At(1000L),
        slot = 1L,
        dueAt = 1000L,
        slotDueAt = 1000L,
        target = owner,
        commandType = "cmd",
        body = "{}",
    )
}
