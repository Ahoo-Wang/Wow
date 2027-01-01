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

import com.mongodb.bulk.BulkWriteResult
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.UpdateOneModel
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.WriteModel
import com.mongodb.client.result.InsertOneResult
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.DB
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.extendedJson
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.findIterableOf
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.indexDocumentOf
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.listCollectionNamesOf
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.listIndexesOf
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.mockClientWithCollections
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.parseJson
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.recordingMongo
import me.ahoo.wow.mongo.ledger.MongoFailureLedger
import me.ahoo.wow.mongo.log.AggregateCollection
import me.ahoo.wow.mongo.log.AppendDeadline
import me.ahoo.wow.mongo.log.MongoCreationClaims
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoLogAccess
import me.ahoo.wow.mongo.log.MongoLogCollections
import me.ahoo.wow.mongo.log.MongoLogDocuments
import me.ahoo.wow.mongo.log.MongoLogLookups
import me.ahoo.wow.mongo.reservation.MongoReservationStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotTables
import me.ahoo.wow.mongo.snapshot.MongoSnapshotWrites
import me.ahoo.wow.mongo.subscription.MongoCheckpointStore
import me.ahoo.wow.mongo.subscription.MongoLeaseStore
import me.ahoo.wow.mongo.timer.MongoTimerIndexes
import me.ahoo.wow.mongo.timer.MongoTimerStore
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.ledger.AwaitedReceipts
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.ReceiptMark
import me.ahoo.wow.spi.ledger.SkippedRange
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerStatus
import org.bson.BsonDocument
import org.bson.BsonString
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Date
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds

/**
 * Golden fail-on-change guard for every frozen MongoDB storage shape (#8631):
 * - Collection naming, `shard_key` name, and every index definition (key lists, unique/sparse flags, partial filters)
 *   across log, claims, snapshots, timers, reservations, checkpoints, leases, members, and failure ledger.
 * - Extended JSON (BSON-typed) write-side documents for the log's partition counters (created at sequence 0, then with
 *   the block a reservation adds, `{node, from, to, collections}`), log streams, void documents, creation claims
 *   (`_id {t, r}`), `access_walk`, snapshots (with `stale_version`, `state_revision`, `schedules`, `access_null`),
 *   snapshot registry, timers, reservations, checkpoints, leases, lease members, and failure ledger entries.
 *
 * Run with `-Dwow-test.snapshot.update=true` to intentionally rewrite the golden files after a deliberate format change.
 */
class MongoFrozenShapeGuardTest {
    @Test
    fun `every MongoDB collection name, shard key, and index specification should match the frozen golden catalog`() {
        val logIndexes = captureLogAndClaimIndexes()
        val snapshotIndexes = captureSnapshotIndexes()
        // No store shards a timer collection, but the `shard_key` of one that is sharded is checked against the log's.
        val timerIndexes = MongoTimerIndexes.ALL.map { parseJson(it.specification) } +
            listOf(captureShardIndex { client, db, col -> MongoShards.shardLog(client, db, col, partitions = 4) })
        val reservationIndexes = listOf(
            captureShardIndex { client, db, col -> MongoShards.shardReservations(client, db, col) },
        )
        val checkpointIndexes = captureCheckpointIndexes()
        checkpointIndexes.keys.assert().containsExactly("wow_checkpoint")
        val leaseIndexes = captureLeaseIndexes()
        val ledgerIndexes = captureLedgerIndexes()

        val catalog = linkedMapOf<String, Any?>(
            "shard_key_name" to MongoShards.SHARD_KEY,
            "collection_names" to linkedMapOf(
                "log_counters" to MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, CONTEXT),
                "log_aggregate" to MongoNames.of(MongoEventLog.PREFIX, CONTEXT, AGGREGATE),
                "log_registry" to MongoEventLog.REGISTRY,
                "snapshot_aggregate" to MongoSnapshotStore.collectionName(CONTEXT, AGGREGATE),
                "snapshot_registry" to MongoSnapshotStore.TABLES,
                "timer_aggregate" to MongoNames.of(MongoTimerStore.PREFIX, CONTEXT, AGGREGATE),
                "timer_registry" to MongoTimerStore.REGISTRY,
                "long_name_limited" to MongoNames.of(
                    MongoEventLog.PREFIX,
                    "very-long-bounded-context-name",
                    "extremely_long_aggregate_root_identifier_name",
                ),
            ),
            "indexes" to linkedMapOf(
                "event_log" to logIndexes["log"],
                "creation_claims" to logIndexes["claims"],
                "snapshots" to snapshotIndexes,
                "timers" to timerIndexes,
                "reservations" to reservationIndexes,
                "checkpoints" to checkpointIndexes["wow_checkpoint"],
                "leases" to leaseIndexes["wow_lease"],
                "lease_members" to leaseIndexes["wow_lease_member"],
                "failure_ledger" to ledgerIndexes,
            ),
        )
        val rendered = WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(catalog) + "\n"
        assertGolden(rendered, GOLDEN_DIR.resolve("mongo-indexes.json"))
    }

    @Test
    fun `every MongoDB write-side BSON document and field type should match the frozen golden shapes`() {
        val documents = linkedMapOf<String, Any?>(
            "log_counter" to MongoFrozenCounterShape.capture(CONTEXT, AGGREGATE),
            "log_stream" to captureLogStreamDocument(),
            "log_void" to captureVoidDocument(),
            "log_sourced" to linkedMapOf(
                "stream" to captureLogStreamDocument(SOURCE).get("source_append_id"),
                "void" to captureVoidDocument(SOURCE),
            ),
            "creation_claim" to captureCreationClaimWrite(),
            "access_walk" to extendedJson(
                MongoLogAccess.documentOf(
                    AccessWalk(
                        schema = "v2-schema",
                        epoch = 2,
                        heads = mapOf(2 to 19L, 0 to 41L),
                        cursor = "0/t1/ord-5",
                        walked = 1200L,
                        completed = false,
                        crossings = 1,
                    ),
                ),
            ),
            "snapshot" to captureSnapshotDocuments(),
            "timer" to captureTimerWrite(),
            "reservation" to captureReservationWrites(),
            "checkpoint" to captureCheckpointWrites(),
            "lease_and_member" to captureLeaseWrites(),
            "failure_ledger" to captureLedgerWrite(),
        )
        val rendered = WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(documents) + "\n"
        assertGolden(rendered, GOLDEN_DIR.resolve("mongo-documents.json"))
    }

    private fun captureLogAndClaimIndexes(): Map<String, List<JsonNode>> {
        val recorded = linkedMapOf<String, MutableList<JsonNode>>()
        val (client, database) = recordingMongo(recorded)
        val registry = database.getCollection(MongoEventLog.REGISTRY)
        val collections = MongoLogCollections(
            client = client,
            database = database,
            registry = registry,
            context = CONTEXT,
            partitions = 4,
            countersName = MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, CONTEXT),
            ddl = Ddl.AUTO,
            sharded = true,
            appendMillis = 5_000L,
        )
        val logName = MongoNames.of(MongoEventLog.PREFIX, CONTEXT, AGGREGATE)
        every { registry.find(any<Bson>()).first() } returns
            Document("_id", logName).append("context", CONTEXT).append("aggregate", AGGREGATE)
        collections.of(AGGREGATE)
        return mapOf(
            "log" to recorded[logName].orEmpty(),
            "claims" to recorded["wow_claim__${CONTEXT}__$AGGREGATE"].orEmpty(),
        )
    }

    private fun captureSnapshotIndexes(): List<JsonNode> {
        val recorded = linkedMapOf<String, MutableList<JsonNode>>()
        val (client, database) = recordingMongo(recorded)
        val col = MongoSnapshotStore.ensure(database, CONTEXT, AGGREGATE, Ddl.AUTO)
        MongoShards.shardSnapshots(client, database, col)
        return recorded[MongoSnapshotStore.collectionName(CONTEXT, AGGREGATE)].orEmpty()
    }

    private fun captureShardIndex(
        action: (MongoClient, MongoDatabase, MongoCollection<Document>) -> Unit,
    ): JsonNode {
        val recorded = linkedMapOf<String, MutableList<JsonNode>>()
        val (client, database) = recordingMongo(recorded)
        val col = database.getCollection("target")
        action(client, database, col)
        return recorded["target"]!!.single()
    }

    private fun captureCheckpointIndexes(): Map<String, List<JsonNode>> {
        val recorded = linkedMapOf<String, MutableList<JsonNode>>()
        val (client, _) = recordingMongo(recorded)
        MongoCheckpointStore(client, DB, dispatcher = Dispatchers.Unconfined, ddl = Ddl.AUTO).createSchema()
        return recorded
    }

    private fun captureLeaseIndexes(): Map<String, List<JsonNode>> {
        val recorded = linkedMapOf<String, MutableList<JsonNode>>()
        val (client, _) = recordingMongo(recorded)
        MongoLeaseStore(client, DB, dispatcher = Dispatchers.Unconfined, ddl = Ddl.AUTO).createSchema()
        return recorded
    }

    private fun captureLedgerIndexes(): List<JsonNode> {
        val recorded = linkedMapOf<String, MutableList<JsonNode>>()
        val (client, _) = recordingMongo(recorded)
        MongoFailureLedger(client, DB, dispatcher = Dispatchers.Unconfined, ddl = Ddl.AUTO).createSchema()
        return recorded[MongoFailureLedger.DEFAULT_COLLECTION].orEmpty()
    }

    private fun captureLogStreamDocument(sourceAppendId: String? = null): JsonNode {
        val stream = EventStreamRecord(
            ref = ORDER_TYPE.ref("t1", "ord-1"),
            version = 2,
            commandId = "cmd-2",
            requestId = "req-2",
            commandType = "shop.order.Pay",
            commitTime = 1_760_950_800_000L,
            events = listOf(
                EventRecord("shop.order.Paid", 1, """{"amount":19.50,"currency":"USD"}"""),
            ),
            scope = Scope("u-owner", "sp-1"),
            causation = Causation("corr-1", "shop.cart/t1/c-1@1"),
            headers = linkedMapOf("app_id" to "checkout-web"),
            operator = Operator("u-op", "t1", actedElsewhere = true),
            access = linkedMapOf(
                "owner" to "u-owner",
                "space" to "sp-1",
                "region" to "eu",
                "tags" to listOf("vip", "gold"),
                "empty" to null,
            ),
            accessVersion = 2,
            accessEpoch = 3,
            keyChanges = KeyChanges.of(
                reserved = listOf(
                    ReservationKey("order-no", ORDER_NO.digestOf("ORD-1")),
                    ReservationKey("sys-lock", SYSTEM_LOCK.digestOf("L-1"), system = true)
                ),
                released = listOf(ReservationKey("order-no", ORDER_NO.digestOf("ORD-0"))),
                hold = "hold-1",
            ),
            appendId = "append-2",
            sourceAppendId = sourceAppendId,
        )
        val doc = MongoLogDocuments(CONTEXT).documentOf(
            partition = 3,
            stream = stream,
            transport = """{"trace":{"traceparent":"00-abc-01"}}""".toByteArray(),
        )
        return extendedJson(doc)
    }

    private fun captureVoidDocument(sourceAppendId: String? = null): JsonNode {
        var inserted: Document? = null
        val appends = mockk<MongoCollection<Document>>(relaxed = true)
        every { appends.withTimeout(any(), any()) } returns appends
        every { appends.insertOne(any<Document>()) } answers {
            inserted = firstArg()
            mockk<InsertOneResult>(relaxed = true)
        }
        val collection = mockk<AggregateCollection>(relaxed = true) {
            every { this@mockk.appends } returns appends
        }
        val lookups = MongoLogLookups(4, MongoLogDocuments(CONTEXT))
        lookups.voidIn(
            collection,
            ORDER_TYPE.ref("t1", "ord-1"),
            "req-void-1",
            sourceAppendId,
            AppendDeadline(5_000L),
        )
        return extendedJson(checkNotNull(inserted))
    }

    private fun captureCreationClaimWrite(): Map<String, Any?> {
        var capturedFilter: Bson? = null
        var capturedUpdate: Bson? = null
        val claimsCol = mockk<MongoCollection<Document>>(relaxed = true) {
            every { findOneAndUpdate(any<Bson>(), any<Bson>(), any<FindOneAndUpdateOptions>()) } answers {
                capturedFilter = firstArg()
                capturedUpdate = secondArg()
                Document("_id", Document("t", "t1").append("r", "req-create-1"))
                    .append("tenant_id", "t1")
                    .append("request_id", "req-create-1")
                    .append("aggregate_id", "ord-new")
                    .append("owner_id", "u-owner")
                    .append("space_id", "sp-1")
                    .append("claimed_at", Date(1_760_950_800_000L))
            }
        }
        val collections = mockk<MongoLogCollections>(relaxed = true) {
            every { claimsOf(ORDER_TYPE) } returns claimsCol
        }
        runBlocking {
            MongoCreationClaims(Dispatchers.Unconfined, collections).claim(
                type = ORDER_TYPE,
                tenantId = "t1",
                requestId = "req-create-1",
                claim = CreationClaim.of("ord-new", Scope("u-owner", "sp-1")),
            )
        }
        val updateBson = checkNotNull(capturedUpdate).toBsonDocument()
        val setOnInsert = updateBson.getDocument("\$setOnInsert")
        // Pin that `claimed_at` is written as a BSON Date while keeping the golden deterministic.
        setOnInsert["claimed_at"]!!.isDateTime.assert().isTrue()
        val normalizedUpdate = BsonDocument(
            "\$setOnInsert",
            BsonDocument().apply {
                setOnInsert.forEach { (k, v) ->
                    put(k, if (k == "claimed_at") BsonString("<BsonDateTime>") else v)
                }
            },
        )
        return linkedMapOf(
            "filter" to extendedJson(checkNotNull(capturedFilter)),
            "update" to extendedJson(normalizedUpdate),
        )
    }

    private fun captureSnapshotDocuments(): Map<String, Any?> {
        val snapshot = SnapshotRecord(
            ref = ORDER_TYPE.ref("t1", "ord-1"),
            version = 4,
            schemaFingerprint = "43bfa906ccc015f9",
            state = """{"total":19.50,"status":"PAID"}""",
            scope = Scope("u-owner", "sp-1"),
            deleted = false,
            firstEventTime = 1_760_950_700_000L,
            lastEventTime = 1_760_950_800_000L,
            access = linkedMapOf("region" to "eu", "missingAttr" to null),
            operator = Operator("u-op", "t1", actedElsewhere = true),
            firstOperator = Operator("u-first", "t1", actedElsewhere = false),
            schedules = linkedMapOf(
                "expire" to ScheduleRule.After(60_000L),
                "daily" to ScheduleRule.Cron("0 0 9 * * *", timeZone = "UTC"),
            ),
            stateRevision = 2,
            epoch = 3,
            appendId = "append-4",
        )
        var registryInserted: Document? = null
        val tablesCollection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { insertOne(any<Document>()) } answers {
                registryInserted = firstArg()
                mockk<InsertOneResult>(relaxed = true)
            }
            every { find(any<Bson>()) } answers {
                findIterableOf(listOfNotNull(registryInserted))
            }
        }
        val formatCollection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } returns findIterableOf(emptyList())
            every { withTimeout(any(), any()) } returns this
        }
        val db = mockk<MongoDatabase>(relaxed = true) {
            every { withTimeout(any(), any()) } returns this
            every { getCollection(MongoSnapshotStore.TABLES) } returns tablesCollection
            every { getCollection(MongoFormat.COLLECTION) } returns formatCollection
            every { listCollectionNames() } returns listCollectionNamesOf(emptyList())
        }
        val table = SnapshotTable(
            revision = 2,
            accessSchema = "region:string",
            epoch = 1,
            rebuilding = true,
            backfilled = false,
            fill = SnapshotFill.BACKFILL,
        )
        MongoSnapshotTables(db, Ddl.NONE, "mongo")
            .replace(MongoSnapshotStore.collectionName(CONTEXT, AGGREGATE), before = null, after = table)
        return linkedMapOf(
            "id" to extendedJson(MongoSnapshotStore.keyOf(snapshot.ref)),
            "guard" to extendedJson(MongoSnapshotWrites.guardOf(snapshot)),
            "unmarked_guard" to extendedJson(MongoSnapshotWrites.unmarkedGuardOf(snapshot)),
            "update" to extendedJson(MongoSnapshotWrites.updateOf(snapshot)),
            "registry_record" to extendedJson(checkNotNull(registryInserted)),
        )
    }

    private fun captureTimerWrite(): Map<String, Any?> {
        var capturedFilter: Bson? = null
        var capturedUpdate: Bson? = null
        val timerColName = MongoNames.of(MongoTimerStore.PREFIX, CONTEXT, AGGREGATE)
        val timerCollection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { listIndexes() } returns listIndexesOf(MongoTimerIndexes.ALL.map(::indexDocumentOf))
            every { updateOne(any<Bson>(), any<Bson>(), any<UpdateOptions>()) } answers {
                capturedFilter = firstArg()
                capturedUpdate = secondArg()
                UpdateResult.acknowledged(1L, 1L, null)
            }
        }
        val registryCollection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } returns findIterableOf(
                listOf(Document("_id", timerColName).append("context", CONTEXT).append("aggregate", AGGREGATE)),
            )
        }
        val (client, _) = mockClientWithCollections(
            mapOf(
                timerColName to timerCollection,
                MongoTimerStore.REGISTRY to registryCollection,
            ),
        )
        val store = MongoTimerStore(
            client = client,
            databaseName = DB,
            context = CONTEXT,
            partitions = 4,
            dispatcher = Dispatchers.Unconfined,
            ddl = Ddl.NONE,
        )
        runBlocking { store.put(sampleTimer()) }
        return linkedMapOf(
            "filter" to extendedJson(checkNotNull(capturedFilter)),
            "update" to extendedJson(checkNotNull(capturedUpdate)),
        )
    }

    private fun sampleTimer(): Timer {
        val owner = ORDER_TYPE.ref("t1", "ord-1")
        return Timer(
            id = "tm-1",
            owner = owner,
            key = "expire",
            version = 3,
            partition = Partitioner.partitionOf(owner, 4),
            rule = ScheduleRule.After(60_000L),
            slot = 1L,
            dueAt = 1_760_950_860_000L,
            target = AggregateType("shop", "payment").ref("t1", "pay-1"),
            commandType = "shop.payment.Expire",
            body = """{"reason":"timeout","fee":2.50}""",
            sourceRequestId = "req-tm-1",
            sourceAppendId = "append-1",
            causation = Causation("corr-1", "shop.order/t1/ord-1@3"),
            headers = linkedMapOf("app_id" to "scheduler"),
            status = TimerStatus.PENDING,
            attempts = 0,
            outcome = null,
            operator = Operator("u-op", "t1", actedElsewhere = false),
            scope = Scope("u-owner", "sp-1"),
            slotDueAt = 1_760_950_860_000L,
            skipped = 0L,
        )
    }

    private fun captureReservationWrites(): Map<String, Any?> {
        var inserted: Document? = null
        val updates = mutableListOf<Pair<Bson, Bson>>()
        val reservations = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find() } returns mockk { every { sort(any()) } returns mockk { every { first() } returns null } }
            every { insertOne(any<Document>()) } answers {
                inserted = firstArg()
                mockk<InsertOneResult>(relaxed = true)
            }
            every { updateOne(any<Bson>(), any<Bson>()) } answers {
                updates += firstArg<Bson>() to secondArg<Bson>()
                UpdateResult.acknowledged(1L, 1L, null)
            }
        }
        val (client, _) = mockClientWithCollections(
            mapOf(MongoNames.of("wow_reservation", CONTEXT, AGGREGATE) to reservations),
        )
        val store = MongoReservationStore(
            client = client,
            databaseName = DB,
            dispatcher = Dispatchers.Unconfined,
            ddl = Ddl.NONE,
            sharding = MongoSharding.NONE,
        )
        val digest = ORDER_NO.digestOf("ORD-1")
        val owner = ORDER_TYPE.ref("t1", "ord-1")
        fun heldBy(sourceAppendId: String?) = ReservationRow.first(
            ReservationHold("hold-1", owner, "req-1", version = 1, sourceAppendId, expiresAt = 1_760_950_830_000L),
        )
        val held = heldBy(sourceAppendId = null)
        runBlocking {
            store.replace(ORDER_NO, digest, null, held)
            store.replace(ORDER_NO, digest, held, ReservationRow.of(ORDER_NO, held).confirmed(owner, 1))
        }
        val (filter, update) = updates.single()
        return linkedMapOf(
            "inserted" to extendedJson(checkNotNull(inserted)),
            "filter" to extendedJson(filter),
            "update" to extendedJson(update),
            "sourced" to heldBy(SOURCE),
        )
    }

    private fun captureCheckpointWrites(): Map<String, Any?> {
        val captured = mutableListOf<UpdateOneModel<Document>>()
        val keys = Document("service", 1).append("lease_group", 1).append("incarnation", 1)
            .append("subscription", 1).append("partition", 1)
        val collection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { listIndexes() } returns listIndexesOf(
                listOf(Document("name", "checkpoint_key").append("unique", true).append("key", keys)),
            )
            every { bulkWrite(any<List<WriteModel<Document>>>(), any<BulkWriteOptions>()) } answers {
                captured += firstArg<List<UpdateOneModel<Document>>>()
                BulkWriteResult.unacknowledged()
            }
        }
        val (client, _) = mockClientWithCollections(mapOf("wow_checkpoint" to collection))
        val store = MongoCheckpointStore(client, DB, dispatcher = Dispatchers.Unconfined, ddl = Ddl.NONE)
        val group = CheckpointGroup(LeaseGroup("shop-service", "shop.log"), "inc-1")
        runBlocking {
            store.saveAll(group, listOf(Checkpoint.of("shop.projector", 2, 42L)))
            store.saveAll(group, listOf(Checkpoint.of("shop.projector", 2, 43L, leaderEpoch = 7)))
        }
        val (save, epochSave) = captured
        return linkedMapOf(
            "checkpoint_filter" to extendedJson(save.filter),
            "checkpoint_update" to extendedJson(checkNotNull(save.update)),
            "checkpoint_epoch_filter" to extendedJson(epochSave.filter),
            "checkpoint_epoch_update" to extendedJson(checkNotNull(epochSave.update)),
        )
    }

    private fun captureLeaseWrites(): Map<String, Any?> {
        var leaseFilter: Bson? = null
        var leasePipeline: List<Bson>? = null
        var memberFilter: Bson? = null
        var memberUpdate: Bson? = null
        val leaseCol = leaseCollectionMock { f, p ->
            leaseFilter = f
            leasePipeline = p
        }
        val memberCol = memberCollectionMock { f, u ->
            memberFilter = f
            memberUpdate = u
        }
        val (client, _) = mockClientWithCollections(
            mapOf("wow_lease" to leaseCol, "wow_lease_member" to memberCol),
        )
        val clock = Clock.fixed(Instant.ofEpochMilli(1_760_950_800_000L), ZoneOffset.UTC)
        val store = MongoLeaseStore(
            client = client,
            databaseName = DB,
            clock = clock,
            dispatcher = Dispatchers.Unconfined,
            ddl = Ddl.NONE,
            wowVersion = "10.0.0",
        )
        runBlocking {
            store.acquire(LeaseGroup("shop-service", "shop.log"), 0, "node-1", 15.seconds)
            store.heartbeat("shop-service", "node-1", "10.0.0.1:9090", 15.seconds, setOf("shop.log"), "")
        }
        return linkedMapOf(
            "lease_filter" to extendedJson(checkNotNull(leaseFilter)),
            "lease_pipeline" to checkNotNull(leasePipeline).map(::extendedJson),
            "member_filter" to extendedJson(checkNotNull(memberFilter)),
            "member_update" to extendedJson(checkNotNull(memberUpdate)),
        )
    }

    private fun leaseCollectionMock(
        onWrite: (Bson, List<Bson>) -> Unit,
    ): MongoCollection<Document> = mockk(relaxed = true) {
        every { withTimeout(any(), any()) } returns this
        every { listIndexes() } returns listIndexesOf(
            listOf(
                Document("name", "lease_key").append("unique", true).append(
                    "key",
                    Document("service", 1).append("lease_group", 1).append("partition", 1),
                ),
            ),
        )
        every { findOneAndUpdate(any<Bson>(), any<List<Bson>>(), any<FindOneAndUpdateOptions>()) } answers {
            onWrite(firstArg(), secondArg())
            Document("service", "shop-service").append("lease_group", "shop.log").append("partition", 0)
                .append("owner", "node-1").append("epoch", 1L).append("expires_at", 1_760_950_815_000L)
        }
    }

    private fun memberCollectionMock(
        onWrite: (Bson, Bson) -> Unit,
    ): MongoCollection<Document> = mockk(relaxed = true) {
        every { withTimeout(any(), any()) } returns this
        every { listIndexes() } returns listIndexesOf(
            listOf(
                Document("name", "member_key").append("unique", true).append(
                    "key",
                    Document("service", 1).append("membership", 1).append("node", 1),
                ),
            ),
        )
        every { updateOne(any<Bson>(), any<Bson>(), any<UpdateOptions>()) } answers {
            onWrite(firstArg(), secondArg())
            UpdateResult.acknowledged(1L, 1L, null)
        }
    }

    private fun captureLedgerWrite(): Map<String, Any?> {
        var ledgerFilter: Bson? = null
        var ledgerUpdate: Bson? = null
        val ledgerCol = mockk<MongoCollection<Document>>(relaxed = true) {
            every { listIndexes() } returns listIndexesOf(
                listOf(
                    Document("name", "ledger_key").append("unique", true).append(
                        "key",
                        Document("service", 1).append("subscription_context", 1).append("subscription", 1)
                            .append("context", 1).append("aggregate", 1).append("tenant_id", 1)
                            .append("aggregate_id", 1),
                    ),
                ),
            )
            every { updateOne(any<Bson>(), any<Bson>(), any<UpdateOptions>()) } answers {
                ledgerFilter = firstArg()
                ledgerUpdate = secondArg()
                UpdateResult.acknowledged(1L, 1L, null)
            }
        }
        val (client, _) = mockClientWithCollections(mapOf(MongoFailureLedger.DEFAULT_COLLECTION to ledgerCol))
        val ledger = MongoFailureLedger(
            client = client,
            databaseName = DB,
            dispatcher = Dispatchers.Unconfined,
            service = "shop-service",
            ddl = Ddl.NONE,
        )
        runBlocking { ledger.replace(null, sampleParkedEntry()) }
        return linkedMapOf(
            "filter" to extendedJson(checkNotNull(ledgerFilter)),
            "update" to extendedJson(checkNotNull(ledgerUpdate)),
        )
    }

    /** An entry with every field set, what was skipped and what is awaited included. */
    private fun sampleParkedEntry(): ParkedAggregate = ParkedAggregate(
        subscription = SubscriptionId("shop", "order.projector"),
        ref = ORDER_TYPE.ref("t1", "ord-1"),
        parkingId = "019a0000-0000-7000-8000-000000000001",
        partition = 2,
        fromVersion = 5,
        reason = "downstream timeout",
        failedAt = 1_760_950_800_000L,
        fromPosition = 99L,
        fromIncarnation = "inc-1",
        skipOnly = false,
        retries = 1,
        lastRetryAt = 1_760_950_805_000L,
        retrySpec = ParkedRetrySpec(maxRetries = 5, initialBackoff = 1.seconds, claimTtl = 30.seconds),
        recoverable = Recoverable.RECOVERABLE,
        request = LedgerRequest.RETRY,
        nextAttemptAt = 1_760_950_810_000L,
        revision = 0L,
        skipped = SkippedRange(from = 7, through = 120),
        awaited = AwaitedReceipts(
            version = 5,
            retries = 1,
            automatic = true,
            commands = linkedSetOf("cmd-2", "cmd-1"),
            receipt = ReceiptMark(partition = 4, position = 41, incarnation = "topic-1"),
            skippedVersions = linkedSetOf(9, 7),
            coveredVersions = linkedSetOf(8, 6),
        ),
        heldThrough = 130,
    )

    private fun assertGolden(actual: String, file: Path) {
        if (UPDATE) {
            file.parent.createDirectories()
            file.writeText(actual)
            return
        }
        if (!file.exists()) {
            throw AssertionError("Missing golden file $file: run with -D$UPDATE_PROP=true to write it.")
        }
        actual.assert().describedAs("Frozen MongoDB guard $file (rewrite with -D$UPDATE_PROP=true)")
            .isEqualTo(file.readText())
    }

    private companion object {
        const val CONTEXT = "shop"
        const val AGGREGATE = "order"
        const val SOURCE = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        val ORDER_TYPE = AggregateType(CONTEXT, AGGREGATE)
        val ORDER_NO = ReservationScope(ORDER_TYPE, "t1", "order-no")
        val SYSTEM_LOCK = ReservationScope(ORDER_TYPE, ReservationScope.SYSTEM_TENANT, "sys-lock")
        const val UPDATE_PROP = "wow-test.snapshot.update"
        val UPDATE = System.getProperty(UPDATE_PROP).equals("true", ignoreCase = true)
        val GOLDEN_DIR: Path = Path.of("src/test/resources/frozen")
    }
}
