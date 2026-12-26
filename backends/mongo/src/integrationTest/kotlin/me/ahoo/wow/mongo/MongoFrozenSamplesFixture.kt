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

import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.IndexOptions
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.log.CreationClaim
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
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.Member
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerStatus
import org.bson.BsonDateTime
import org.bson.BsonDocument
import org.bson.BsonObjectId
import org.bson.BsonString
import org.bson.Document
import org.bson.json.JsonMode
import org.bson.json.JsonWriterSettings
import org.bson.types.ObjectId
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readLines
import kotlin.time.Duration.Companion.seconds

/**
 * Shared domain model, deterministic sample fixtures, release-version parsing, and raw MongoDB BSON dump/restore
 * helpers for [MongoFrozenSamplesTest] (#10425).
 */
internal object MongoFrozenSamplesFixture {
    const val CONTEXT = "shop"
    const val AGGREGATE = "order"
    const val SERVICE = "shop-service"
    const val PARTITIONS = 4
    const val FIXED_TIME = 1_760_950_800_000L
    const val INDEXES_FILE = "indexes.json"
    const val RECORDS_FILE = "records.json"
    const val UPDATE_PROP = "wow-test.snapshot.update"

    val FIXED_CLOCK: Clock = Clock.fixed(Instant.ofEpochMilli(FIXED_TIME), ZoneOffset.UTC)
    val ORDER_TYPE = AggregateType(CONTEXT, AGGREGATE)
    val ORDER_REF: AggregateRef = ORDER_TYPE.ref("t1", "ord-1")
    val DELETED_REF: AggregateRef = ORDER_TYPE.ref("t1", "ord-2")
    val ORDER_PARTITION: Int = Partitioner.partitionOf(ORDER_REF, PARTITIONS)
    val OPEN_BLOCK_REF: AggregateRef = generateSequence(1) { it + 1 }
        .map { ORDER_TYPE.ref("t1", "ord-open-$it") }
        .first { Partitioner.partitionOf(it, PARTITIONS) != ORDER_PARTITION }
    val OPEN_BLOCK_PARTITION: Int = Partitioner.partitionOf(OPEN_BLOCK_REF, PARTITIONS)

    val LEASE_GROUP = LeaseGroup(SERVICE, "$CONTEXT.log")
    val CHECKPOINT_GROUP = CheckpointGroup(LEASE_GROUP, "inc-1")
    val SUBSCRIPTION_ID = SubscriptionId(CONTEXT, "order.projector")
    val ORDER_NO_SCOPE = ReservationScope.of(ORDER_TYPE, "t1", "order-no")
    val SYSTEM_LOCK_SCOPE = ReservationScope.of(ORDER_TYPE, ReservationScope.SYSTEM_TENANT, "sys-lock")
    val ORDER_NO_DIGEST: String = ORDER_NO_SCOPE.digestOf("ORD-1")
    val SYSTEM_LOCK_DIGEST: String = SYSTEM_LOCK_SCOPE.digestOf("LOCK-1")
    const val VOID_REQUEST_ID = "req-void-1"
    const val CLAIM_REQUEST_ID = "req-claim-1"

    val OWNER_SCOPE = Scope("u-owner", "sp-1")
    val OPERATOR = Operator("u-op", "t1", actedElsewhere = true)
    val FIRST_OPERATOR = Operator("u-first", "t1", actedElsewhere = false)
    val STREAM_TRANSPORT: ByteArray = """{"envelope":"frozen-10-0-0"}""".toByteArray(Charsets.UTF_8)
    val EXTENDED_JSON: JsonWriterSettings = JsonWriterSettings.builder().outputMode(JsonMode.EXTENDED).build()

    data class Placed(val item: String, val amount: BigDecimal)
    data class Paid(val amount: BigDecimal, val note: String)

    data class OrderState(
        var item: String = "",
        var total: BigDecimal = BigDecimal.ZERO,
        var paid: BigDecimal = BigDecimal.ZERO,
        var note: String = "",
    )

    val ORDER_MODEL = aggregate<OrderState>(CONTEXT, AGGREGATE) {
        initial { OrderState() }
        evolve<Placed> {
            item = it.item
            total = it.amount
        }
        evolve<Paid> {
            paid = paid.add(it.amount)
            note = it.note
        }
    }

    val CODEC = EventCodec()

    val EXPECTED_REPLAYED_STATE = OrderState(
        item = "Widget",
        total = BigDecimal("19.50"),
        paid = BigDecimal("19.50"),
        note = "card",
    )

    data class FrozenRelease(
        val raw: String,
        val major: Int,
        val minor: Int,
        val patch: Int,
        val preRelease: String?,
    ) : Comparable<FrozenRelease> {
        val minorDirectory: String get() = "$major.$minor.0"
        val isPreReleaseOfMinor: Boolean get() = patch == 0 && preRelease != null

        override fun compareTo(other: FrozenRelease): Int =
            compareValuesBy(this, other, FrozenRelease::major, FrozenRelease::minor, FrozenRelease::patch)

        companion object {
            private val VERSION = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?$""")
            private val MINOR_DIR = Regex("""^(\d+)\.(\d+)\.0$""")

            fun parse(raw: String): FrozenRelease {
                val match = requireNotNull(VERSION.matchEntire(raw.trim())) {
                    "Unexpected project version in gradle.properties: '$raw'"
                }
                return FrozenRelease(
                    raw = raw.trim(),
                    major = match.groupValues[1].toInt(),
                    minor = match.groupValues[2].toInt(),
                    patch = match.groupValues[3].toInt(),
                    preRelease = match.groupValues[4].takeIf { it.isNotEmpty() },
                )
            }

            fun isMinorDirectory(name: String): Boolean = MINOR_DIR.matches(name)
        }
    }

    data class ExpectedMongoSample(
        val streams: List<EventStreamRecord>,
        val openBlockStream: EventStreamRecord,
        val expectedState: OrderState,
        val creationClaim: CreationClaim,
        val accessWalk: AccessWalk,
        val activeSnapshot: SnapshotRecord,
        val deletedSnapshot: SnapshotRecord,
        val snapshotTable: SnapshotTable,
        val pendingTimer: Timer,
        val parkedTimer: Timer,
        val tenantReservation: String,
        val systemReservation: String,
        val lease: Lease,
        val member: Member,
        val checkpoints: List<Checkpoint>,
        val parkedActive: ParkedAggregate,
        val parkedSkipOnly: ParkedAggregate,
    )

    fun expectedOf(release: String): ExpectedMongoSample {
        // Older frozen releases keep their exact baseline (and override fields added in later minors here).
        require(FrozenRelease.isMinorDirectory(release)) { "Unexpected release directory: $release" }
        return ExpectedMongoSample(
            streams = listOf(streamV1(), streamV2()),
            openBlockStream = openBlockStream(),
            expectedState = EXPECTED_REPLAYED_STATE,
            creationClaim = CreationClaim.of("ord-claimed", OWNER_SCOPE),
            accessWalk = sampleAccessWalk(),
            activeSnapshot = activeSnapshot(),
            deletedSnapshot = deletedSnapshot(),
            snapshotTable = sampleSnapshotTable(),
            pendingTimer = pendingTimer(),
            parkedTimer = parkedTimer(),
            tenantReservation = tenantReservationRow(),
            systemReservation = systemReservationRow(),
            lease = expectedLease(),
            member = expectedMember(),
            checkpoints = listOf(
                Checkpoint.of("order.projector", ORDER_PARTITION, 2L, leaderEpoch = 4),
                Checkpoint.of("order.audit", OPEN_BLOCK_PARTITION, 1L),
            ),
            parkedActive = parkedActive(),
            parkedSkipOnly = parkedSkipOnly(),
        )
    }

    fun streamV1(): EventStreamRecord = EventStreamRecord(
        ref = ORDER_REF,
        version = 1,
        commandId = "cmd-1",
        requestId = "req-1",
        commandType = "$CONTEXT.$AGGREGATE.Place",
        commitTime = FIXED_TIME,
        events = listOf(CODEC.encode(ORDER_MODEL, Placed("Widget", BigDecimal("19.50")))),
        scope = OWNER_SCOPE,
        causation = Causation("corr-1", "$CONTEXT.cart/t1/c-1@1"),
        headers = linkedMapOf("app_id" to "checkout-web"),
        operator = FIRST_OPERATOR,
        access = linkedMapOf("owner" to "u-owner", "space" to "sp-1", "region" to "eu", "tags" to listOf("vip")),
        accessVersion = 1,
        accessEpoch = 1,
        keyChanges = KeyChanges.of(
            reserved = listOf(
                ReservationKey("order-no", ORDER_NO_DIGEST),
                ReservationKey("sys-lock", SYSTEM_LOCK_DIGEST, system = true),
            ),
            released = emptyList(),
            hold = "hold-1",
        ),
    )

    fun streamV2(): EventStreamRecord = EventStreamRecord(
        ref = ORDER_REF,
        version = 2,
        commandId = "cmd-2",
        requestId = "req-2",
        commandType = "$CONTEXT.$AGGREGATE.Pay",
        commitTime = FIXED_TIME + 1_000L,
        events = listOf(CODEC.encode(ORDER_MODEL, Paid(BigDecimal("19.50"), "card"))),
        scope = OWNER_SCOPE,
        causation = Causation("corr-2", "$CONTEXT.payment/t1/p-1@1"),
        headers = linkedMapOf("app_id" to "checkout-web", "channel" to "mobile"),
        operator = OPERATOR,
        access = linkedMapOf("owner" to "u-owner", "space" to "sp-1", "region" to "eu", "empty" to null),
        accessVersion = 2,
        accessEpoch = 1,
        keyChanges = KeyChanges.of(
            reserved = emptyList(),
            released = listOf(ReservationKey("order-no", ORDER_NO_SCOPE.digestOf("ORD-0"))),
            hold = null,
        ),
    )

    fun openBlockStream(): EventStreamRecord = EventStreamRecord(
        ref = OPEN_BLOCK_REF,
        version = 1,
        commandId = "cmd-open-1",
        requestId = "req-open-1",
        commandType = "$CONTEXT.$AGGREGATE.Place",
        commitTime = FIXED_TIME + 2_000L,
        events = listOf(CODEC.encode(ORDER_MODEL, Placed("Gadget", BigDecimal("7.25")))),
        scope = OWNER_SCOPE,
        causation = Causation("corr-open-1", "$CONTEXT.cart/t1/c-open@1"),
        headers = linkedMapOf("app_id" to "checkout-web"),
        operator = FIRST_OPERATOR,
        access = linkedMapOf("owner" to "u-owner", "space" to "sp-1"),
        accessVersion = 1,
        accessEpoch = 1,
    )

    fun sampleAccessWalk(): AccessWalk = AccessWalk(
        schema = "v2-schema",
        epoch = 2,
        heads = linkedMapOf(ORDER_PARTITION to 2L, OPEN_BLOCK_PARTITION to 1L),
        cursor = "5:ord-1t1",
        walked = 12L,
        completed = false,
        crossings = 1,
    )

    fun activeSnapshot(): SnapshotRecord = SnapshotRecord.of(
        ref = ORDER_REF,
        version = 2,
        schemaFingerprint = "fp-order-v1",
        state = WowJson.mapper.writeValueAsString(EXPECTED_REPLAYED_STATE),
        scope = OWNER_SCOPE,
        access = linkedMapOf("region" to "eu", "nullableAttr" to null),
        firstEventTime = FIXED_TIME,
        lastEventTime = FIXED_TIME + 1_000L,
        operator = OPERATOR,
        firstOperator = FIRST_OPERATOR,
        schedules = linkedMapOf(
            "remind" to ScheduleRule.Cron("0 0 9 * * *", timeZone = "UTC"),
            "expire" to ScheduleRule.After(60_000L),
        ),
        deleted = false,
        stateRevision = 2,
        epoch = 2,
    )

    fun deletedSnapshot(): SnapshotRecord = SnapshotRecord.of(
        ref = DELETED_REF,
        version = 1,
        schemaFingerprint = "fp-order-v1",
        state = """{"item":"Legacy","total":5.00,"paid":0,"note":"closed"}""",
        scope = OWNER_SCOPE,
        access = linkedMapOf("region" to "us"),
        firstEventTime = FIXED_TIME - 5_000L,
        lastEventTime = FIXED_TIME - 5_000L,
        operator = OPERATOR,
        firstOperator = FIRST_OPERATOR,
        schedules = emptyMap(),
        deleted = true,
        stateRevision = 2,
        epoch = 3,
    )

    fun sampleSnapshotTable(): SnapshotTable = SnapshotTable.of(
        revision = 2,
        accessSchema = "v2-schema",
        epoch = 3,
        rebuilding = true,
        backfilled = false,
        fill = SnapshotFill.BACKFILL,
        removed = false,
        generation = 2,
        marks = 1L,
    )

    fun pendingTimer(): Timer = Timer(
        id = "tm-pending-1",
        owner = ORDER_REF,
        key = "remind",
        version = 2,
        partition = ORDER_PARTITION,
        rule = ScheduleRule.Cron("0 0 9 * * *", timeZone = "UTC"),
        dueAt = FIXED_TIME + 60_000L,
        target = AggregateType(CONTEXT, "payment").ref("t1", "pay-1"),
        commandType = "$CONTEXT.payment.Remind",
        body = """{"orderId":"ord-1","fee":2.50}""",
        slot = 3L,
        causation = Causation("corr-timer-1", "$CONTEXT.$AGGREGATE/t1/ord-1@2"),
        headers = linkedMapOf("app_id" to "scheduler"),
        operator = OPERATOR,
        status = TimerStatus.PENDING,
        attempts = 1,
        outcome = "transient-timeout",
        scope = OWNER_SCOPE,
        slotDueAt = FIXED_TIME + 55_000L,
        skipped = 1L,
        expireFrom = FIXED_TIME + 300_000L,
    )

    fun parkedTimer(): Timer = Timer(
        id = "tm-parked-1",
        owner = ORDER_REF,
        key = "parked-job",
        version = 2,
        partition = ORDER_PARTITION,
        rule = ScheduleRule.After(30_000L),
        dueAt = FIXED_TIME + 30_000L,
        target = ORDER_REF,
        commandType = "$CONTEXT.$AGGREGATE.Cancel",
        body = """{"reason":"timeout"}""",
        slot = 2L,
        causation = Causation("corr-timer-2", "$CONTEXT.$AGGREGATE/t1/ord-1@2"),
        headers = linkedMapOf("app_id" to "scheduler"),
        operator = FIRST_OPERATOR,
        status = TimerStatus.PARKED,
        attempts = 3,
        outcome = "downstream-503",
        scope = OWNER_SCOPE,
        slotDueAt = FIXED_TIME + 30_000L,
        skipped = 0L,
        expireFrom = FIXED_TIME + 120_000L,
    )

    fun tenantReservationRow(): String {
        val held = ReservationRow.first(
            ReservationHold("hold-1", ORDER_REF, "req-1", version = 1, expiresAt = FIXED_TIME + 30_000L),
        )
        return ReservationRow.of(ORDER_NO_SCOPE, held).confirmed(ORDER_REF, 1)
    }

    fun systemReservationRow(): String = ReservationRow.first(
        ReservationHold("hold-sys", ORDER_REF, "req-1", version = 1, expiresAt = FIXED_TIME + 30_000L),
    )

    fun expectedLease(): Lease = Lease(
        group = LEASE_GROUP,
        partition = ORDER_PARTITION,
        owner = "node-1",
        epoch = 1L,
        expiresAt = FIXED_TIME + 15_000L,
    )

    fun expectedMember(): Member = Member(
        service = SERVICE,
        node = "node-1",
        address = "10.0.0.1:9090",
        expiresAt = FIXED_TIME + 15_000L,
        groups = setOf(LEASE_GROUP.name),
        wowVersion = "10.0.0",
    )

    fun parkedActive(): ParkedAggregate = ParkedAggregate(
        subscription = SUBSCRIPTION_ID,
        ref = ORDER_REF,
        partition = ORDER_PARTITION,
        fromVersion = 1,
        reason = "downstream-timeout",
        failedAt = FIXED_TIME,
        fromPosition = 1L,
        skipOnly = false,
        retries = 2,
        lastRetryAt = FIXED_TIME + 5_000L,
        retrySpec = ParkedRetrySpec(maxRetries = 5, initialBackoff = 10.seconds, claimTtl = 30.seconds),
        recoverable = Recoverable.RECOVERABLE,
        request = LedgerRequest.RETRY,
        nextAttemptAt = FIXED_TIME + 15_000L,
        revision = 3L,
        fromIncarnation = "inc-1",
        parkingId = "park-1",
    )

    fun parkedSkipOnly(): ParkedAggregate = ParkedAggregate(
        subscription = SUBSCRIPTION_ID,
        ref = DELETED_REF,
        partition = Partitioner.partitionOf(DELETED_REF, PARTITIONS),
        fromVersion = 1,
        reason = "schema-incompatible",
        failedAt = FIXED_TIME + 2_000L,
        fromPosition = 2L,
        skipOnly = true,
        retries = 0,
        lastRetryAt = null,
        retrySpec = null,
        recoverable = Recoverable.UNRECOVERABLE,
        request = LedgerRequest.SKIP,
        nextAttemptAt = null,
        revision = 1L,
        fromIncarnation = "inc-1",
        parkingId = "park-2",
    )

    fun currentProjectRelease(): FrozenRelease {
        val properties = findGradleProperties()
        val raw = properties.readLines()
            .firstOrNull { it.startsWith("version=") }
            ?.substringAfter("version=")
            ?.trim()
            ?: error("Missing version= in $properties")
        return FrozenRelease.parse(raw)
    }

    fun versionedDirectories(root: Path): List<Path> {
        if (!root.exists()) return emptyList()
        return Files.list(root).use { stream ->
            stream.filter { it.isDirectory() && FrozenRelease.isMinorDirectory(it.name) }
                .toList()
                .sortedBy { FrozenRelease.parse(it.name) }
        }
    }

    private fun findGradleProperties(): Path {
        var dir: Path? = Path.of("").toAbsolutePath()
        while (dir != null) {
            val candidate = dir.resolve("gradle.properties")
            if (candidate.exists()) return candidate
            dir = dir.parent
        }
        error("Could not locate root gradle.properties from ${Path.of("").toAbsolutePath()}")
    }

    /** Dumps every collection's non-`_id_` index definitions in deterministic collection and index-name order. */
    fun dumpIndexes(database: MongoDatabase): ObjectNode {
        val root = WowJson.mapper.createObjectNode()
        val collections = database.listCollectionNames().into(mutableListOf()).sorted()
        collections.forEach { name ->
            val indexes = database.getCollection(name).listIndexes()
                .into(mutableListOf())
                .filterNot { it.getString("name") == "_id_" }
                .sortedBy { it.getString("name") }
            val array = WowJson.mapper.createArrayNode()
            indexes.forEach { index ->
                val spec = Document()
                spec["name"] = index.getString("name")
                spec["key"] = index.get("key", Document::class.java)
                if (index.getBoolean("unique", false)) spec["unique"] = true
                if (index.getBoolean("sparse", false)) spec["sparse"] = true
                index.get("partialFilterExpression", Document::class.java)?.let {
                    spec["partialFilterExpression"] = it
                }
                index["expireAfterSeconds"]?.let { spec["expireAfterSeconds"] = it }
                array.add(WowJson.mapper.readTree(spec.toBsonDocument().toJson(EXTENDED_JSON)))
            }
            root.set(name, array)
        }
        return root
    }

    /**
     * Dumps every collection's raw BSON documents as Canonical Extended JSON, normalizing only store-drawn fields:
     * `claimed_at` on creation claims, `blocks[].node` / `gap_node` sequencer UUIDs, and auto-generated `ObjectId`
     * `_id` values.
     */
    fun dumpCollections(database: MongoDatabase): ObjectNode {
        val root = WowJson.mapper.createObjectNode()
        root.set("expected_state", WowJson.mapper.valueToTree(EXPECTED_REPLAYED_STATE))
        val collectionsNode = WowJson.mapper.createObjectNode()
        val nodeMap = linkedMapOf<String, String>()
        val collections = database.listCollectionNames().into(mutableListOf()).sorted()
        collections.forEach { name ->
            val rawDocs = database.getCollection(name, BsonDocument::class.java).find().into(mutableListOf())
            val normalized = rawDocs.map { doc -> canonicalizeKeys(normalizeStoreDrawn(name, doc.clone(), nodeMap)) }
            val sorted = normalized.sortedBy { sortKeyOf(it) }
            var syntheticId = 0
            val array = WowJson.mapper.createArrayNode()
            sorted.forEach { doc ->
                if (doc["_id"] is BsonObjectId) {
                    syntheticId++
                    doc["_id"] = BsonObjectId(ObjectId(syntheticId.toString(16).padStart(24, '0')))
                }
                array.add(WowJson.mapper.readTree(doc.toJson(EXTENDED_JSON)))
            }
            collectionsNode.set(name, array)
        }
        root.set("collections", collectionsNode)
        return root
    }

    private val PRESERVED_SUBTREES = setOf("_id", "events", "state", "access", "headers", "schedules", "rule")

    /**
     * Sorts store-owned document keys canonically (`_id` first, then lexicographical) so MongoDB's non-deterministic
     * upsert filter-field ordering never flakes pre-release equality checks, while preserving exact field order inside
     * `_id` composite keys and serialized payload/map subtrees.
     */
    private fun canonicalizeKeys(doc: BsonDocument, preserveOrder: Boolean = false): BsonDocument {
        val result = BsonDocument()
        val keys = if (preserveOrder) {
            doc.keys.toList()
        } else {
            doc.keys.sortedWith(compareBy<String> { if (it == "_id") 0 else 1 }.thenBy { it })
        }
        keys.forEach { key ->
            result[key] = canonicalizeValue(
                doc.getValue(key),
                preserveOrder = preserveOrder || key in PRESERVED_SUBTREES,
            )
        }
        return result
    }

    private fun canonicalizeValue(value: org.bson.BsonValue, preserveOrder: Boolean): org.bson.BsonValue = when {
        value.isDocument -> canonicalizeKeys(value.asDocument(), preserveOrder = preserveOrder)
        value.isArray -> org.bson.BsonArray(value.asArray().map { canonicalizeValue(it, preserveOrder) })
        else -> value
    }

    private fun normalizeStoreDrawn(
        collection: String,
        doc: BsonDocument,
        nodeMap: MutableMap<String, String>,
    ): BsonDocument {
        if (collection.startsWith("wow_claim__") && doc.containsKey("claimed_at")) {
            doc["claimed_at"] = BsonDateTime(FIXED_TIME)
        }
        if (doc.containsKey("gap_node") && doc["gap_node"]?.isString == true) {
            val raw = doc.getString("gap_node").value
            doc["gap_node"] = BsonString(nodeMap.getOrPut(raw) { "node-${nodeMap.size + 1}" })
        }
        if (doc.containsKey("blocks") && doc["blocks"]?.isArray == true) {
            doc.getArray("blocks").forEach { elem ->
                if (elem.isDocument) {
                    val block = elem.asDocument()
                    if (block.containsKey("node") && block["node"]?.isString == true) {
                        val raw = block.getString("node").value
                        block["node"] = BsonString(nodeMap.getOrPut(raw) { "node-${nodeMap.size + 1}" })
                    }
                }
            }
        }
        return doc
    }

    private fun sortKeyOf(doc: BsonDocument): String {
        val copy = doc.clone()
        if (copy["_id"] is BsonObjectId) {
            copy.remove("_id")
        }
        return copy.toJson(EXTENDED_JSON)
    }

    /** Creates every collection and index from [indexes] and inserts every raw BSON document from [records]. */
    fun restoreDatabase(database: MongoDatabase, indexes: JsonNode, records: JsonNode) {
        (indexes as ObjectNode).properties().forEach { (collectionName, indexArray) ->
            database.createCollection(collectionName)
            val collection = database.getCollection(collectionName)
            (indexArray as ArrayNode).forEach { specNode ->
                val spec = BsonDocument.parse(WowJson.mapper.writeValueAsString(specNode))
                val key = spec.getDocument("key")
                val options = IndexOptions().name(spec.getString("name").value)
                if (spec.getBoolean("unique", org.bson.BsonBoolean.FALSE).value) {
                    options.unique(true)
                }
                if (spec.getBoolean("sparse", org.bson.BsonBoolean.FALSE).value) {
                    options.sparse(true)
                }
                if (spec.containsKey("partialFilterExpression")) {
                    options.partialFilterExpression(spec.getDocument("partialFilterExpression"))
                }
                if (spec.containsKey("expireAfterSeconds")) {
                    options.expireAfter(spec.getNumber("expireAfterSeconds").longValue(), TimeUnit.SECONDS)
                }
                collection.createIndex(key, options)
            }
        }

        val collectionsNode = records.get("collections") as ObjectNode
        collectionsNode.properties().forEach { (collectionName, docsNode) ->
            val docs = buildList {
                (docsNode as ArrayNode).forEach { docNode ->
                    add(BsonDocument.parse(WowJson.mapper.writeValueAsString(docNode)))
                }
            }
            if (docs.isNotEmpty()) {
                database.getCollection(collectionName, BsonDocument::class.java).insertMany(docs)
            }
        }
    }
}
