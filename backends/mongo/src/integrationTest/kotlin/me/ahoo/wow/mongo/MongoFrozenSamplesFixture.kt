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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.spi.access.AccessWalk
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
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.seconds

/**
 * Shared domain model, release-pinned frozen sample literals, and query schemas for [MongoFrozenSamplesTest] (#10425);
 * raw MongoDB BSON dump/restore helpers live in [MongoFrozenSamplesIo].
 */
internal object MongoFrozenSamplesFixture {
    const val CONTEXT = "shop"
    const val AGGREGATE = "order"
    const val REMOVED_AGGREGATE = "legacy"
    const val SERVICE = "shop-service"
    const val PARTITIONS = 4
    const val FIXED_TIME = 1_760_950_800_000L
    const val INDEXES_FILE = "indexes.json"
    const val RECORDS_FILE = "records.json"
    const val VOID_REQUEST_ID = "req-void-1"

    /** A void of a command a timer sent, and the commit that set its schedule. */
    const val SOURCED_VOID_REQUEST_ID = "req-void-2"
    const val VOID_SOURCE = "append-source-9"
    const val CLAIM_REQUEST_ID = "req-claim-1"
    const val BIG_LONG = 9_007_199_254_740_993L

    val FIXED_CLOCK: Clock = Clock.fixed(Instant.ofEpochMilli(FIXED_TIME), ZoneOffset.UTC)
    val ORDER_TYPE = AggregateType(CONTEXT, AGGREGATE)
    val REMOVED_TYPE = AggregateType(CONTEXT, REMOVED_AGGREGATE)
    val ORDER_REF: AggregateRef = ORDER_TYPE.ref("t1", "ord-1")
    val DELETED_REF: AggregateRef = ORDER_TYPE.ref("t1", "ord-2")
    val REMAINS_REF: AggregateRef = ORDER_TYPE.ref("t1", "ord-remains")
    val ORDER_PARTITION: Int = Partitioner.partitionOf(ORDER_REF, PARTITIONS)

    /** Partition 0: holds an open foreign counter block (`1..256`) that the reader seals on post-read append. */
    val OPEN_BLOCK_REF: AggregateRef = firstRefInPartition("ord-open", 0)
    val OPEN_BLOCK_PARTITION: Int = Partitioner.partitionOf(OPEN_BLOCK_REF, PARTITIONS)

    /** Partition 2: holds a frozen `gap: "sealed"` placeholder at sequence 1 followed by `SEALED_REF` at sequence 2. */
    val SEALED_REF: AggregateRef = firstRefInPartition("ord-sealed", 2)
    val SEALED_PARTITION: Int = Partitioner.partitionOf(SEALED_REF, PARTITIONS)

    /** Partition 3: holds minimal (unstamped/anonymous) and rejection streams isolated from partitions 0..2. */
    val MINIMAL_REF: AggregateRef = firstRefInPartition("ord-min", 3)
    val REJECTION_REF: AggregateRef = firstRefInPartition("ord-rej", 3)
    val EXTRA_PARTITION: Int = Partitioner.partitionOf(MINIMAL_REF, PARTITIONS)

    val LEASE_GROUP = LeaseGroup(SERVICE, "$CONTEXT.log")
    val CHECKPOINT_GROUP = CheckpointGroup(LEASE_GROUP, "inc-1")
    val SUBSCRIPTION_ID = SubscriptionId(CONTEXT, "order.projector")
    val ORDER_NO_SCOPE = ReservationScope.of(ORDER_TYPE, "t1", "order-no")
    val SYSTEM_LOCK_SCOPE = ReservationScope.of(ORDER_TYPE, ReservationScope.SYSTEM_TENANT, "sys-lock")
    const val ORDER_NO_DIGEST = "67e8350fa8acce40f76b5bd3c154fe87c0410ad8318f44fe815c7012071053b6"
    const val ORDER_NO_OLD_DIGEST = "3f9dabfc02f925871a769127d7f1c1ed3f1385e34d81bad263cb7eab1e88d447"
    const val SYSTEM_LOCK_DIGEST = "84d937d3687a40555c02b36d76e27ee8fc2202fea2ed6d7ecce8523398277cd4"

    val OWNER_SCOPE = Scope("u-owner", "sp-1")
    val OPERATOR = Operator("u-op", "t1", actedElsewhere = true)
    val FIRST_OPERATOR = Operator("u-first", "t1", actedElsewhere = false)
    val STREAM_TRANSPORT: ByteArray = """{"envelope":"frozen-10-0-0"}""".toByteArray(Charsets.UTF_8)

    private fun firstRefInPartition(prefix: String, partition: Int): AggregateRef =
        generateSequence(1) { it + 1 }
            .map { ORDER_TYPE.ref("t1", "$prefix-$it") }
            .first { Partitioner.partitionOf(it, PARTITIONS) == partition }

    data class Placed(val item: String, val amount: BigDecimal)
    data class Paid(val amount: BigDecimal, val note: String)
    data class Audited(val bigNumber: Long, val flag: Boolean, val nothing: String?, val items: List<String>)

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
        evolve<Audited> { }
    }

    val CODEC = EventCodec()

    val ORDER_MANIFEST = Manifest(
        contexts = listOf(
            ContextManifest(
                CONTEXT,
                aggregates = listOf(
                    AggregateManifest(
                        AGGREGATE,
                        state = StateManifest("OrderState"),
                        access = listOf(
                            AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING),
                            AccessAttributeManifest("tags", AccessAttributeManifest.Type.STRING, multiple = true),
                            AccessAttributeManifest("rank", AccessAttributeManifest.Type.INTEGER),
                            AccessAttributeManifest("vip", AccessAttributeManifest.Type.BOOLEAN),
                            AccessAttributeManifest("nullableAttr", AccessAttributeManifest.Type.STRING),
                        ),
                    ),
                ),
            ),
        ),
    )

    val SNAPSHOT_SCHEMA_DECLARATION: QuerySchemaDeclaration = querySchema {
        field("access.region") { types(QueryValueType.STRING) }
        field("access.tags") { items { types(QueryValueType.STRING) } }
        field("access.rank") { types(QueryValueType.INTEGER) }
        field("access.vip") { types(QueryValueType.BOOLEAN) }
        field("access.nullableAttr") { types(QueryValueType.STRING) }
        field("state.item") { types(QueryValueType.STRING) }
        field("state.total") { types(QueryValueType.DECIMAL) }
        field("state.paid") { types(QueryValueType.DECIMAL) }
        field("state.note") { types(QueryValueType.STRING) }
    }

    data class ExpectedMongoSample(
        val release: String,
        val orderStreams: List<EventStreamRecord>,
        val openBlockStream: EventStreamRecord,
        val sealedStream: EventStreamRecord,
        val minimalStream: EventStreamRecord,
        val rejectionStream: EventStreamRecord,
        val expectedRejection: Rejection,
        val expectedV1WrittenAt: Long,
        val expectedState: OrderState,
        val expectedReplayedSchedules: Map<String, ScheduleRule>,
        val creationClaim: CreationClaim,
        val accessWalk: AccessWalk,
        val activeSnapshot: SnapshotRecord,
        val deletedSnapshot: SnapshotRecord,
        val minimalSnapshot: SnapshotRecord,
        val snapshotTable: SnapshotTable,
        val removedSnapshotTable: SnapshotTable,
        val pendingCronTimer: Timer,
        val pendingAtTimer: Timer,
        val firingTimer: Timer,
        val parkingTimer: Timer,
        val parkedTimer: Timer,
        val firedTimer: Timer,
        val cancelledTimer: Timer,
        val tenantReservation: String,
        val systemReservation: String,
        val lease: Lease,
        val member: Member,
        val checkpoints: List<Checkpoint>,
        val parkedActive: ParkedAggregate,
        val parkedSkipOnly: ParkedAggregate,
        val parkedUnknown: ParkedAggregate,
        val parkedRemains: ParkedAggregate,
        val expectedActiveSnapshotQuery: String,
        val expectedOrderEventsQuery: List<String>,
    )

    /**
     * Returns immutable, release-pinned expectations for [release]. Every frozen release keeps its own literal
     * baseline so future additive fields in `10.1+` never silently alter `10.0.0`'s expectations.
     */
    fun expectedOf(release: String): ExpectedMongoSample = when (release) {
        "10.0.0" -> expected10_0_0()
        else -> error("No frozen MongoDB expectations registered for release: $release")
    }

    private fun expected10_0_0(): ExpectedMongoSample = ExpectedMongoSample(
        release = "10.0.0",
        orderStreams = listOf(streamV1Literal(), streamV2Literal()),
        openBlockStream = openBlockStreamLiteral(),
        sealedStream = sealedStreamLiteral(),
        minimalStream = minimalStreamLiteral(),
        rejectionStream = rejectionStreamLiteral(),
        expectedRejection = Rejection("wow.test.rejected", "insufficient funds", mapOf("limit" to 100)),
        expectedV1WrittenAt = FIXED_TIME + 5_000L,
        expectedState = OrderState("Widget", BigDecimal("19.50"), BigDecimal("19.50"), "card"),
        expectedReplayedSchedules = mapOf("at-check" to ScheduleRule.At.of(FIXED_TIME + 90_000L)),
        creationClaim = CreationClaim.of("ord-claimed", OWNER_SCOPE),
        accessWalk = accessWalkLiteral(),
        activeSnapshot = activeSnapshotLiteral(),
        deletedSnapshot = deletedSnapshotLiteral(),
        minimalSnapshot = minimalSnapshotLiteral(),
        snapshotTable = snapshotTableLiteral(),
        removedSnapshotTable = removedSnapshotTableLiteral(),
        pendingCronTimer = pendingCronTimerLiteral(),
        pendingAtTimer = pendingAtTimerLiteral(),
        firingTimer = firingTimerLiteral(),
        parkingTimer = parkingTimerLiteral(),
        parkedTimer = parkedTimerLiteral(),
        firedTimer = firedTimerLiteral(),
        cancelledTimer = cancelledTimerLiteral(),
        tenantReservation = """{"conf":{"tenantId":"t1","id":"ord-1","version":1}}""",
        systemReservation = """{"holds":[{"id":"hold-sys","tenantId":"t1","aggregateId":"ord-1",""" +
            """"requestId":"req-1","version":1,"expiresAt":1760950830000}]}""",
        lease = Lease(LEASE_GROUP, ORDER_PARTITION, "node-1", 1L, FIXED_TIME + 15_000L),
        member = memberLiteral(),
        checkpoints = listOf(
            Checkpoint.of("order.projector", ORDER_PARTITION, 2L, leaderEpoch = 4),
            Checkpoint.of("order.audit", OPEN_BLOCK_PARTITION, 1L),
        ),
        parkedActive = parkedActiveLiteral(),
        parkedSkipOnly = parkedSkipOnlyLiteral(),
        parkedUnknown = parkedUnknownLiteral(),
        parkedRemains = parkedRemainsLiteral(),
        expectedActiveSnapshotQuery = EXPECTED_ACTIVE_SNAPSHOT_QUERY_10_0_0,
        expectedOrderEventsQuery = listOf(EXPECTED_ORDER_EVENT_1_QUERY_10_0_0, EXPECTED_ORDER_EVENT_2_QUERY_10_0_0),
    )

    private fun accessWalkLiteral(): AccessWalk = AccessWalk(
        schema = "v2-schema",
        epoch = 2,
        heads = linkedMapOf(ORDER_PARTITION to 2L, OPEN_BLOCK_PARTITION to 1L),
        cursor = "5:ord-1t1",
        walked = 12L,
        completed = false,
        crossings = 1,
    )

    private fun snapshotTableLiteral(): SnapshotTable = SnapshotTable.of(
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

    private fun removedSnapshotTableLiteral(): SnapshotTable = SnapshotTable.of(
        revision = 1,
        accessSchema = "v1-schema",
        epoch = 2,
        rebuilding = false,
        backfilled = true,
        fill = SnapshotFill.SUBSCRIPTION,
        removed = true,
        generation = 1,
        marks = 0L,
    )

    private fun memberLiteral(): Member = Member(
        service = SERVICE,
        node = "node-1",
        address = "10.0.0.1:9090",
        expiresAt = FIXED_TIME + 15_000L,
        groups = setOf(LEASE_GROUP.name),
        wowVersion = "10.0.0",
    )

    private fun streamV1Literal(): EventStreamRecord = EventStreamRecord(
        ref = ORDER_REF,
        version = 1,
        commandId = "cmd-1",
        requestId = "req-1",
        commandType = "$CONTEXT.$AGGREGATE.Place",
        commitTime = FIXED_TIME,
        events = listOf(EventRecord("shop.order.Placed", 1, """{"item":"Widget","amount":19.50}""")),
        scope = OWNER_SCOPE,
        causation = Causation("corr-1", "$CONTEXT.cart/t1/c-1@1"),
        headers = linkedMapOf(
            "app_id" to "checkout-web",
            EventStreamRecord.WRITTEN_AT to (FIXED_TIME + 5_000L).toString(),
            EventStreamRecord.TRANSFORMED_FROM to "shop.order.LegacyPlace",
            EventStreamRecord.TRANSFORMED_FROM_ID to "legacy-1",
        ),
        operator = FIRST_OPERATOR,
        access = linkedMapOf(
            "owner" to "u-owner",
            "space" to "sp-1",
            "region" to "eu",
            "tags" to listOf("gold", "vip"),
            "rank" to 4_200_000_000L,
            "vip" to true,
        ),
        accessVersion = 1,
        accessEpoch = 1,
        keyChanges = KeyChanges.ofText(
            """{"hold":"hold-1","reserved":[{"namespace":"order-no","digest":"$ORDER_NO_DIGEST"},""" +
                """{"namespace":"sys-lock","digest":"$SYSTEM_LOCK_DIGEST","system":true}]}""",
        ),
        appendId = "append-1",
    )

    private fun streamV2Literal(): EventStreamRecord = EventStreamRecord(
        ref = ORDER_REF,
        version = 2,
        commandId = "cmd-2",
        requestId = "req-2",
        commandType = "$CONTEXT.$AGGREGATE.Pay",
        commitTime = FIXED_TIME + 1_000L,
        events = listOf(
            EventRecord("shop.order.Paid", 1, """{"amount":19.50,"note":"card"}"""),
            EventRecord(
                "wow.schedule.ScheduleSet",
                1,
                """{"key":"at-check","rule":{"type":"at","epochMillis":1760950890000},""" +
                    """"target":{"type":{"context":"shop","name":"order"},"tenantId":"t1","id":"ord-1"},""" +
                    """"commandType":"shop.order.Verify","command":{"check":true}}""",
            ),
        ),
        scope = OWNER_SCOPE,
        causation = Causation("corr-2", "$CONTEXT.payment/t1/p-1@1"),
        headers = linkedMapOf("app_id" to "checkout-web", "channel" to "mobile"),
        operator = OPERATOR,
        access = linkedMapOf(
            "owner" to "u-owner",
            "space" to "sp-1",
            "region" to "eu",
            "tags" to listOf("vip"),
            "rank" to 4_200_000_000L,
            "vip" to true,
            "nullableAttr" to null,
        ),
        accessVersion = 2,
        accessEpoch = 1,
        keyChanges = KeyChanges.ofText(
            """{"released":[{"namespace":"order-no","digest":"$ORDER_NO_OLD_DIGEST"}]}""",
        ),
        appendId = "append-2",
        sourceAppendId = "append-source-2",
    )

    private fun openBlockStreamLiteral(): EventStreamRecord = EventStreamRecord(
        ref = OPEN_BLOCK_REF,
        version = 1,
        commandId = "cmd-open-1",
        requestId = "req-open-1",
        commandType = "$CONTEXT.$AGGREGATE.Place",
        commitTime = FIXED_TIME + 2_000L,
        events = listOf(EventRecord("shop.order.Placed", 1, """{"item":"Gadget","amount":7.25}""")),
        scope = OWNER_SCOPE,
        causation = Causation("corr-open-1", "$CONTEXT.cart/t1/c-open@1"),
        headers = linkedMapOf("app_id" to "checkout-web"),
        operator = FIRST_OPERATOR,
        access = linkedMapOf("owner" to "u-owner", "space" to "sp-1"),
        accessVersion = 1,
        accessEpoch = 1,
        appendId = "append-open-1",
    )

    private fun sealedStreamLiteral(): EventStreamRecord = EventStreamRecord(
        ref = SEALED_REF,
        version = 1,
        commandId = "cmd-sealed-1",
        requestId = "req-sealed-1",
        commandType = "$CONTEXT.$AGGREGATE.Place",
        commitTime = FIXED_TIME + 2_500L,
        events = listOf(EventRecord("shop.order.Placed", 1, """{"item":"Sealed","amount":3.00}""")),
        scope = OWNER_SCOPE,
        causation = null,
        headers = emptyMap(),
        operator = FIRST_OPERATOR,
        access = linkedMapOf("owner" to "u-owner", "space" to "sp-1"),
        accessVersion = 1,
        accessEpoch = 1,
        appendId = "append-sealed-1",
    )

    private fun minimalStreamLiteral(): EventStreamRecord = EventStreamRecord(
        ref = MINIMAL_REF,
        version = 1,
        commandId = "cmd-min-1",
        requestId = "req-min-1",
        commandType = "$CONTEXT.$AGGREGATE.Audit",
        commitTime = FIXED_TIME + 3_000L,
        events = listOf(
            EventRecord(
                "shop.order.Audited",
                1,
                """{"bigNumber":$BIG_LONG,"flag":true,"nothing":null,"items":["a","b"]}""",
            ),
        ),
        scope = Scope.NONE,
        causation = null,
        headers = emptyMap(),
        operator = null,
        access = null,
        accessVersion = null,
        accessEpoch = 0,
        keyChanges = null,
        appendId = "append-min-1",
    )

    private fun rejectionStreamLiteral(): EventStreamRecord = EventStreamRecord(
        ref = REJECTION_REF,
        version = 1,
        commandId = "cmd-rej-1",
        requestId = "req-rej-1",
        commandType = "$CONTEXT.$AGGREGATE.Pay",
        commitTime = FIXED_TIME + 4_000L,
        events = listOf(
            EventRecord("shop.order.Audited", 1, """{"bigNumber":1,"flag":false,"nothing":null,"items":[]}"""),
        ),
        scope = OWNER_SCOPE,
        causation = null,
        headers = linkedMapOf(
            EventStreamRecord.REJECTION_CODE to "wow.test.rejected",
            EventStreamRecord.REJECTION_MESSAGE to "insufficient funds",
            EventStreamRecord.REJECTION_EXTENSIONS to """{"limit":100}""",
        ),
        operator = OPERATOR,
        access = null,
        accessVersion = null,
        accessEpoch = 0,
        appendId = "append-rej-1",
    )

    private fun activeSnapshotLiteral(): SnapshotRecord = SnapshotRecord.of(
        ref = ORDER_REF,
        version = 2,
        schemaFingerprint = "fp-order-v1",
        state = """{"item":"Widget","total":19.50,"paid":19.50,"note":"card"}""",
        scope = OWNER_SCOPE,
        access = linkedMapOf(
            "region" to "eu",
            "tags" to listOf("vip"),
            "rank" to 4_200_000_000L,
            "vip" to true,
            "nullableAttr" to null,
        ),
        firstEventTime = FIXED_TIME,
        lastEventTime = FIXED_TIME + 1_000L,
        operator = OPERATOR,
        firstOperator = FIRST_OPERATOR,
        schedules = linkedMapOf(
            "remind" to ScheduleRule.Cron("0 0 9 * * *", timeZone = "UTC", misfire = Misfire.CATCH_UP),
            "expire" to ScheduleRule.After(60_000L),
            "at-check" to ScheduleRule.At.of(FIXED_TIME + 90_000L),
        ),
        deleted = false,
        stateRevision = 2,
        epoch = 2,
        appendId = "append-2",
    )

    private fun deletedSnapshotLiteral(): SnapshotRecord = SnapshotRecord.of(
        ref = DELETED_REF,
        version = 1,
        schemaFingerprint = "fp-order-v1",
        state = """{"item":"Legacy","total":5.00,"paid":0,"note":"closed"}""",
        scope = OWNER_SCOPE,
        access = linkedMapOf("region" to "us", "rank" to 1L, "vip" to false),
        firstEventTime = FIXED_TIME - 5_000L,
        lastEventTime = FIXED_TIME - 5_000L,
        operator = OPERATOR,
        firstOperator = FIRST_OPERATOR,
        schedules = emptyMap(),
        deleted = true,
        stateRevision = 2,
        epoch = 3,
        appendId = "append-1",
    )

    private fun minimalSnapshotLiteral(): SnapshotRecord = SnapshotRecord.of(
        ref = MINIMAL_REF,
        version = 1,
        schemaFingerprint = "fp-order-v1",
        state = """{"item":"","total":0,"paid":0,"note":""}""",
        scope = Scope.NONE,
        access = emptyMap(),
        firstEventTime = FIXED_TIME + 3_000L,
        lastEventTime = FIXED_TIME + 3_000L,
        operator = null,
        firstOperator = null,
        schedules = emptyMap(),
        deleted = false,
        stateRevision = 1,
        epoch = 1,
        appendId = "append-1",
    )

    private fun pendingCronTimerLiteral(): Timer = Timer(
        id = "tm-pending-cron",
        owner = ORDER_REF,
        key = "remind",
        version = 2,
        partition = ORDER_PARTITION,
        rule = ScheduleRule.Cron("0 0 9 * * *", timeZone = "UTC", misfire = Misfire.CATCH_UP),
        dueAt = FIXED_TIME + 60_000L,
        target = AggregateType(CONTEXT, "payment").ref("t1", "pay-1"),
        commandType = "$CONTEXT.payment.Remind",
        body = """{"orderId":"ord-1","fee":2.50}""",
        sourceRequestId = "req-tm-pending-cron",
        sourceAppendId = "append-1",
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

    private fun pendingAtTimerLiteral(): Timer = Timer(
        id = "tm-pending-at",
        owner = ORDER_REF,
        key = "at-check",
        version = 2,
        partition = ORDER_PARTITION,
        rule = ScheduleRule.At.of(FIXED_TIME + 90_000L),
        dueAt = FIXED_TIME + 90_000L,
        target = ORDER_REF,
        commandType = "$CONTEXT.$AGGREGATE.Verify",
        body = """{"check":true}""",
        sourceRequestId = "req-tm-pending-at",
        sourceAppendId = "append-1",
        slot = 1L,
        causation = Causation("corr-timer-at", "$CONTEXT.$AGGREGATE/t1/ord-1@2"),
        headers = linkedMapOf("app_id" to "scheduler"),
        operator = OPERATOR,
        status = TimerStatus.PENDING,
        attempts = 0,
        outcome = null,
        scope = OWNER_SCOPE,
        slotDueAt = FIXED_TIME + 90_000L,
        skipped = 0L,
        expireFrom = null,
    )

    private fun firingTimerLiteral(): Timer = Timer(
        id = "tm-firing-1",
        owner = ORDER_REF,
        key = "firing-job",
        version = 2,
        partition = ORDER_PARTITION,
        rule = ScheduleRule.After(40_000L),
        dueAt = FIXED_TIME + 45_000L,
        target = ORDER_REF,
        commandType = "$CONTEXT.$AGGREGATE.Touch",
        body = """{"step":1}""",
        sourceRequestId = "req-tm-firing-1",
        sourceAppendId = "append-1",
        slot = 1L,
        causation = Causation("corr-timer-fire", "$CONTEXT.$AGGREGATE/t1/ord-1@2"),
        headers = linkedMapOf("app_id" to "scheduler"),
        operator = OPERATOR,
        status = TimerStatus.FIRING,
        attempts = 1,
        outcome = null,
        scope = OWNER_SCOPE,
        slotDueAt = FIXED_TIME + 40_000L,
        skipped = 0L,
        expireFrom = null,
    )

    private fun parkingTimerLiteral(): Timer = Timer(
        id = "tm-parking-1",
        owner = ORDER_REF,
        key = "parking-job",
        version = 2,
        partition = ORDER_PARTITION,
        rule = ScheduleRule.After(35_000L),
        dueAt = FIXED_TIME + 48_000L,
        target = ORDER_REF,
        commandType = "$CONTEXT.$AGGREGATE.Cancel",
        body = """{"reason":"parking"}""",
        sourceRequestId = "req-tm-parking-1",
        sourceAppendId = "append-1",
        slot = 1L,
        causation = Causation("corr-timer-parking", "$CONTEXT.$AGGREGATE/t1/ord-1@2"),
        headers = linkedMapOf("app_id" to "scheduler"),
        operator = OPERATOR,
        status = TimerStatus.PARKING,
        attempts = 3,
        outcome = "downstream-503",
        scope = OWNER_SCOPE,
        slotDueAt = FIXED_TIME + 35_000L,
        skipped = 0L,
        expireFrom = null,
    )

    private fun parkedTimerLiteral(): Timer = Timer(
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
        sourceRequestId = "req-tm-parked-1",
        sourceAppendId = "append-1",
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

    private fun firedTimerLiteral(): Timer = Timer(
        id = "tm-fired-1",
        owner = ORDER_REF,
        key = "fired-job",
        version = 2,
        partition = ORDER_PARTITION,
        rule = ScheduleRule.After(10_000L),
        dueAt = FIXED_TIME + 10_000L,
        target = ORDER_REF,
        commandType = "$CONTEXT.$AGGREGATE.Done",
        body = """{"ok":true}""",
        sourceRequestId = "req-tm-fired-1",
        sourceAppendId = "append-1",
        slot = 1L,
        causation = Causation("corr-timer-done", "$CONTEXT.$AGGREGATE/t1/ord-1@2"),
        headers = emptyMap(),
        operator = FIRST_OPERATOR,
        status = TimerStatus.FIRED,
        attempts = 1,
        outcome = "committed",
        scope = OWNER_SCOPE,
        slotDueAt = FIXED_TIME + 10_000L,
        skipped = 0L,
        expireFrom = null,
    )

    private fun cancelledTimerLiteral(): Timer = Timer(
        id = "tm-cancelled-1",
        owner = ORDER_REF,
        key = "cancelled-job",
        version = 2,
        partition = ORDER_PARTITION,
        rule = ScheduleRule.After(20_000L),
        dueAt = FIXED_TIME + 20_000L,
        target = ORDER_REF,
        commandType = "$CONTEXT.$AGGREGATE.Abort",
        body = """{}""",
        sourceRequestId = "req-tm-cancelled-1",
        sourceAppendId = "append-1",
        slot = 1L,
        causation = null,
        headers = emptyMap(),
        operator = null,
        status = TimerStatus.CANCELLED,
        attempts = 0,
        outcome = null,
        scope = Scope.NONE,
        slotDueAt = FIXED_TIME + 20_000L,
        skipped = 0L,
        expireFrom = null,
    )
}

private fun parkedActiveLiteral(): ParkedAggregate = ParkedAggregate(
    subscription = MongoFrozenSamplesFixture.SUBSCRIPTION_ID,
    ref = MongoFrozenSamplesFixture.ORDER_REF,
    partition = MongoFrozenSamplesFixture.ORDER_PARTITION,
    fromVersion = 1,
    reason = "downstream-timeout",
    failedAt = MongoFrozenSamplesFixture.FIXED_TIME,
    fromPosition = 1L,
    skipOnly = false,
    retries = 2,
    lastRetryAt = MongoFrozenSamplesFixture.FIXED_TIME + 5_000L,
    retrySpec = ParkedRetrySpec(maxRetries = 5, initialBackoff = 10.seconds, claimTtl = 30.seconds),
    recoverable = Recoverable.RECOVERABLE,
    request = LedgerRequest.RETRY,
    nextAttemptAt = MongoFrozenSamplesFixture.FIXED_TIME + 15_000L,
    revision = 3L,
    fromIncarnation = "inc-1",
    parkingId = "park-1",
    awaited = AwaitedReceipts.of(
        version = 1,
        retries = 2,
        automatic = true,
        commands = setOf("cmd-await-1"),
        receipt = ReceiptMark.of(partition = 0, position = 7L, incarnation = "inc-rcpt"),
        skippedVersions = setOf(1),
        coveredVersions = setOf(2, 3),
    ),
    heldThrough = 4L,
)

private fun parkedSkipOnlyLiteral(): ParkedAggregate = ParkedAggregate(
    subscription = MongoFrozenSamplesFixture.SUBSCRIPTION_ID,
    ref = MongoFrozenSamplesFixture.DELETED_REF,
    partition = Partitioner.partitionOf(MongoFrozenSamplesFixture.DELETED_REF, MongoFrozenSamplesFixture.PARTITIONS),
    fromVersion = 1,
    reason = "schema-incompatible",
    failedAt = MongoFrozenSamplesFixture.FIXED_TIME + 2_000L,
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

private fun parkedUnknownLiteral(): ParkedAggregate = ParkedAggregate(
    subscription = MongoFrozenSamplesFixture.SUBSCRIPTION_ID,
    ref = MongoFrozenSamplesFixture.MINIMAL_REF,
    partition = Partitioner.partitionOf(MongoFrozenSamplesFixture.MINIMAL_REF, MongoFrozenSamplesFixture.PARTITIONS),
    fromVersion = 1,
    reason = "unclassified-error",
    failedAt = MongoFrozenSamplesFixture.FIXED_TIME + 3_000L,
    fromPosition = 3L,
    skipOnly = false,
    retries = 0,
    lastRetryAt = null,
    retrySpec = null,
    recoverable = Recoverable.UNKNOWN,
    request = null,
    nextAttemptAt = null,
    revision = 0L,
    fromIncarnation = null,
    parkingId = "park-3",
)

private fun parkedRemainsLiteral(): ParkedAggregate = ParkedAggregate(
    subscription = MongoFrozenSamplesFixture.SUBSCRIPTION_ID,
    ref = MongoFrozenSamplesFixture.REMAINS_REF,
    partition = Partitioner.partitionOf(MongoFrozenSamplesFixture.REMAINS_REF, MongoFrozenSamplesFixture.PARTITIONS),
    fromVersion = 1,
    reason = "",
    failedAt = MongoFrozenSamplesFixture.FIXED_TIME + 4_000L,
    fromPosition = 4L,
    skipOnly = false,
    retries = 0,
    lastRetryAt = null,
    retrySpec = null,
    recoverable = Recoverable.UNKNOWN,
    request = null,
    nextAttemptAt = MongoFrozenSamplesFixture.FIXED_TIME + 86_400_000L,
    revision = 2L,
    fromIncarnation = "inc-1",
    parkingId = "park-4",
    parked = false,
    skipped = SkippedRange.of(from = 1L, through = 4L),
    awaited = AwaitedReceipts.of(
        version = 2,
        retries = 1,
        automatic = true,
        commands = setOf("cmd-await-2"),
        receipt = ReceiptMark.of(partition = 0, position = 8L, incarnation = "inc-rcpt"),
        skippedVersions = setOf(1),
    ),
)

private const val EXPECTED_ACTIVE_SNAPSHOT_QUERY_10_0_0 = """
    {
      "tenantId": "t1",
      "aggregateId": "ord-1",
      "version": 2,
      "firstEventTime": 1760950800000,
      "lastEventTime": 1760950801000,
      "ownerId": "u-owner",
      "spaceId": "sp-1",
      "deleted": false,
      "access": {"region": "eu", "tags": ["vip"], "rank": 4200000000, "vip": true, "nullableAttr": null},
      "operator": {"id": "u-op", "tenantId": "t1", "actedElsewhere": true},
      "firstOperator": {"id": "u-first", "tenantId": "t1", "actedElsewhere": false},
      "schedules": {
        "remind": {"type": "cron", "expression": "0 0 9 * * *", "timeZone": "UTC", "misfire": "catch-up"},
        "expire": {"type": "after", "millis": 60000},
        "at-check": {"type": "at", "epochMillis": 1760950890000}
      },
      "state": {"item": "Widget", "total": 19.50, "paid": 19.50, "note": "card"}
    }
"""

private const val EXPECTED_ORDER_EVENT_1_QUERY_10_0_0 = """
    {
      "tenantId": "t1",
      "aggregateId": "ord-1",
      "version": 1,
      "commandId": "cmd-1",
      "requestId": "req-1",
      "commandType": "shop.order.Place",
      "commitTime": 1760950800000,
      "ownerId": "u-owner",
      "spaceId": "sp-1",
      "access": {
        "owner": "u-owner",
        "space": "sp-1",
        "region": "eu",
        "tags": ["gold", "vip"],
        "rank": 4200000000,
        "vip": true
      },
      "operator": {"id": "u-first", "tenantId": "t1", "actedElsewhere": false},
      "events": [{"name": "shop.order.Placed", "revision": 1, "body": {"item": "Widget", "amount": 19.50}}]
    }
"""

private const val EXPECTED_ORDER_EVENT_2_QUERY_10_0_0 = """
    {
      "tenantId": "t1",
      "aggregateId": "ord-1",
      "version": 2,
      "commandId": "cmd-2",
      "requestId": "req-2",
      "commandType": "shop.order.Pay",
      "commitTime": 1760950801000,
      "ownerId": "u-owner",
      "spaceId": "sp-1",
      "access": {
        "owner": "u-owner",
        "space": "sp-1",
        "region": "eu",
        "tags": ["vip"],
        "rank": 4200000000,
        "vip": true,
        "nullableAttr": null
      },
      "operator": {"id": "u-op", "tenantId": "t1", "actedElsewhere": true},
      "events": [
        {"name": "shop.order.Paid", "revision": 1, "body": {"amount": 19.50, "note": "card"}},
        {
          "name": "wow.schedule.ScheduleSet",
          "revision": 1,
          "body": {
            "key": "at-check",
            "rule": {"type": "at", "epochMillis": 1760950890000},
            "target": {"type": {"context": "shop", "name": "order"}, "tenantId": "t1", "id": "ord-1"},
            "commandType": "shop.order.Verify",
            "command": {"check": true}
          }
        }
      ]
    }
"""
