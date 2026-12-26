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

package me.ahoo.wow.postgres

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
import me.ahoo.wow.postgres.subscription.PostgresDatabaseLife
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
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
import org.postgresql.util.PGobject
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.Statement
import java.sql.Types
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import javax.sql.DataSource
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readLines
import kotlin.time.Duration.Companion.seconds

/**
 * Shared domain model, deterministic sample fixtures, release-version parsing, and raw PostgreSQL dump/restore
 * helpers for [PostgresFrozenSamplesTest] (#10425).
 */
internal object PostgresFrozenSamplesFixture {
    const val CONTEXT = "shop"
    const val AGGREGATE = "order"
    const val SERVICE = "shop-service"
    const val PARTITIONS = 4
    const val FIXED_TIME = 1_760_950_800_000L
    const val FIXED_LIFE = "00000000-0000-4000-8000-000000000001"
    const val SCHEMA_FILE = "schema.sql"
    const val RECORDS_FILE = "records.json"
    const val UPDATE_PROP = "wow-test.snapshot.update"

    val FIXED_CLOCK: Clock = Clock.fixed(Instant.ofEpochMilli(FIXED_TIME), ZoneOffset.UTC)
    val ORDER_TYPE = AggregateType(CONTEXT, AGGREGATE)
    val ORDER_REF: AggregateRef = ORDER_TYPE.ref("t1", "ord-1")
    val DELETED_REF: AggregateRef = ORDER_TYPE.ref("t1", "ord-2")
    val ORDER_PARTITION: Int = Partitioner.partitionOf(ORDER_REF, PARTITIONS)
    val LEASE_GROUP = LeaseGroup(SERVICE, "$CONTEXT.log")
    val CHECKPOINT_GROUP = CheckpointGroup(LEASE_GROUP, "inc-1")
    val SUBSCRIPTION_ID = SubscriptionId(CONTEXT, "order.projector")
    val ORDER_NO_SCOPE = ReservationScope.of(ORDER_TYPE, "t1", "order-no")
    val SYSTEM_LOCK_SCOPE = ReservationScope.of(ORDER_TYPE, ReservationScope.SYSTEM_TENANT, "sys-lock")
    val ORDER_NO_DIGEST: String = ORDER_NO_SCOPE.digestOf("ORD-1")
    val SYSTEM_LOCK_DIGEST: String = SYSTEM_LOCK_SCOPE.digestOf("LOCK-1")
    const val VOID_REQUEST_ID = "req-void-1"

    val OWNER_SCOPE = Scope("u-owner", "sp-1")
    val OPERATOR = Operator("u-op", "t1", actedElsewhere = true)
    val FIRST_OPERATOR = Operator("u-first", "t1", actedElsewhere = false)
    val STREAM_TRANSPORT: ByteArray = """{"envelope":"frozen-10-0-0"}""".toByteArray(Charsets.UTF_8)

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

    data class ExpectedPostgresSample(
        val streams: List<EventStreamRecord>,
        val expectedState: OrderState,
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
        val databaseLife: String,
    )

    fun expectedOf(release: String): ExpectedPostgresSample {
        // Older frozen releases keep their exact baseline (and override fields added in later minors here).
        require(FrozenRelease.isMinorDirectory(release)) { "Unexpected release directory: $release" }
        return ExpectedPostgresSample(
            streams = listOf(streamV1(), streamV2()),
            expectedState = EXPECTED_REPLAYED_STATE,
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
                Checkpoint.of("order.audit", (ORDER_PARTITION + 1) % PARTITIONS, 1L),
            ),
            parkedActive = parkedActive(),
            parkedSkipOnly = parkedSkipOnly(),
            databaseLife = FIXED_LIFE,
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

    fun sampleAccessWalk(): AccessWalk = AccessWalk(
        schema = "v2-schema",
        epoch = 2,
        heads = linkedMapOf(0 to 4L, ORDER_PARTITION to 2L),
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

    /** Wraps [delegate] to record every `CREATE ...` DDL statement executed against PostgreSQL in exact order. */
    class DdlRecordingDataSource(private val delegate: DataSource) : DataSource by delegate {
        private val statements = LinkedHashSet<String>()

        fun recorded(): List<String> = synchronized(statements) { statements.toList() }

        override fun getConnection(): Connection = wrapConnection(delegate.connection)

        override fun getConnection(username: String?, password: String?): Connection =
            wrapConnection(delegate.getConnection(username, password))

        private fun wrapConnection(connection: Connection): Connection =
            Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(Connection::class.java),
            ) { _, method, args ->
                val result = method.invoke(connection, *(args ?: emptyArray()))
                if (method.name == "createStatement" && result is Statement) {
                    wrapStatement(result)
                } else {
                    result
                }
            } as Connection

        private fun wrapStatement(statement: Statement): Statement =
            Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(Statement::class.java),
            ) { _, method, args ->
                persistentDdlOf(method.name, args)?.let { sql ->
                    synchronized(statements) { statements += sql }
                }
                method.invoke(statement, *(args ?: emptyArray()))
            } as Statement

        private fun persistentDdlOf(methodName: String, args: Array<out Any?>?): String? {
            if (methodName != "execute" && methodName != "executeUpdate") return null
            val sql = (args?.firstOrNull() as? String)?.trim() ?: return null
            val isCreate = sql.startsWith("CREATE ", ignoreCase = true)
            val isTemp = sql.startsWith("CREATE TEMP ", ignoreCase = true)
            return sql.takeIf { isCreate && !isTemp }
        }
    }

    /** Dumps every table in the current schema in deterministic table, column, and primary-key order. */
    fun dumpSchemaTables(connection: Connection): ObjectNode {
        val root = WowJson.mapper.createObjectNode()
        root.set("expected_state", WowJson.mapper.valueToTree(EXPECTED_REPLAYED_STATE))
        val tablesNode = WowJson.mapper.createObjectNode()
        for (table in listTables(connection)) {
            val columns = tableColumns(connection, table)
            val pkColumns = primaryKeyColumns(connection, table)
            val orderClause = pkColumns.joinToString(", ") { "\"$it\"" }
            val selectColumns = columns.joinToString(", ") { "\"${it.first}\"" }
            val rowsArray = WowJson.mapper.createArrayNode()
            val sql = "SELECT $selectColumns FROM \"$table\"" +
                if (orderClause.isNotEmpty()) " ORDER BY $orderClause" else ""
            connection.createStatement().use { stmt ->
                stmt.executeQuery(sql).use { rs ->
                    while (rs.next()) {
                        val row = WowJson.mapper.createObjectNode()
                        columns.forEachIndexed { idx, (name, udt) ->
                            putColumnValue(row, table, name, udt, rs, idx + 1)
                        }
                        rowsArray.add(row)
                    }
                }
            }
            tablesNode.set(table, rowsArray)
        }
        root.set("tables", tablesNode)
        return root
    }

    private fun putColumnValue(
        row: ObjectNode,
        table: String,
        column: String,
        udt: String,
        rs: java.sql.ResultSet,
        index: Int,
    ) {
        if (table == PostgresDatabaseLife.TABLE && column == "life") {
            row.put(column, FIXED_LIFE)
            return
        }
        when (udt) {
            "int4" -> rs.getInt(index).let { if (rs.wasNull()) row.putNull(column) else row.put(column, it) }
            "int8" -> rs.getLong(index).let { if (rs.wasNull()) row.putNull(column) else row.put(column, it) }
            "bool" -> rs.getBoolean(index).let { if (rs.wasNull()) row.putNull(column) else row.put(column, it) }
            else -> putObjectColumnValue(row, column, udt, rs, index)
        }
    }

    private fun putObjectColumnValue(
        row: ObjectNode,
        column: String,
        udt: String,
        rs: java.sql.ResultSet,
        index: Int,
    ) {
        when (udt) {
            "jsonb" -> rs.getString(index)?.let { row.set(column, WowJson.mapper.readTree(it)) } ?: row.putNull(column)
            "bytea" -> rs.getBytes(index)?.let { row.put(column, Base64.getEncoder().encodeToString(it)) }
                ?: row.putNull(column)
            "_text" -> {
                val array = rs.getArray(index)
                if (array == null) {
                    row.putNull(column)
                } else {
                    val jsonArray = WowJson.mapper.createArrayNode()
                    (array.array as Array<*>).forEach { jsonArray.add(it.toString()) }
                    row.set(column, jsonArray)
                }
            }
            else -> rs.getString(index)?.let { row.put(column, it) } ?: row.putNull(column)
        }
    }

    /** Executes every semicolon-terminated DDL statement from [schemaSql] and inserts all raw rows from [records]. */
    fun restoreSchema(connection: Connection, schemaSql: String, records: JsonNode) {
        splitSqlStatements(schemaSql).forEach { ddl ->
            connection.createStatement().use { it.execute(ddl) }
        }
        val tablesNode = records.get("tables") as ObjectNode
        tablesNode.properties().forEach { (table, rowsNode) ->
            val rows = rowsNode as ArrayNode
            if (rows.isEmpty) return@forEach
            val columnTypes = tableColumns(connection, table).toMap()
            rows.forEach { rowNode ->
                val obj = rowNode as ObjectNode
                val names = obj.propertyNames().toList()
                val cols = names.joinToString(", ") { "\"$it\"" }
                val placeholders = names.joinToString(", ") { "?" }
                val sql = "INSERT INTO \"$table\" ($cols) VALUES ($placeholders)"
                connection.prepareStatement(sql).use { stmt ->
                    names.forEachIndexed { idx, name ->
                        bindColumnValue(connection, stmt, idx + 1, columnTypes.getValue(name), obj.get(name))
                    }
                    stmt.executeUpdate()
                }
            }
        }
    }

    private fun bindColumnValue(
        connection: Connection,
        stmt: java.sql.PreparedStatement,
        index: Int,
        udt: String,
        value: JsonNode?,
    ) {
        if (value == null || value.isNull) {
            stmt.setNull(index, nullSqlType(udt))
            return
        }
        when (udt) {
            "int4" -> stmt.setInt(index, value.intValue())
            "int8" -> stmt.setLong(index, value.longValue())
            "bool" -> stmt.setBoolean(index, value.booleanValue())
            "jsonb" -> stmt.setObject(
                index,
                PGobject().apply {
                    type = "jsonb"
                    this.value = WowJson.mapper.writeValueAsString(value)
                },
            )
            "bytea" -> stmt.setBytes(index, Base64.getDecoder().decode(value.asString()))
            "_text" -> {
                val items = buildList { (value as ArrayNode).forEach { add(it.asString()) } }.toTypedArray()
                stmt.setArray(index, connection.createArrayOf("text", items))
            }
            else -> stmt.setString(index, value.asString())
        }
    }

    private fun nullSqlType(udt: String): Int = when (udt) {
        "int4" -> Types.INTEGER
        "int8" -> Types.BIGINT
        "bool" -> Types.BOOLEAN
        "bytea" -> Types.BINARY
        "_text" -> Types.ARRAY
        "jsonb" -> Types.OTHER
        else -> Types.VARCHAR
    }

    fun splitSqlStatements(sql: String): List<String> {
        val cleaned = sql.lineSequence()
            .filterNot { it.trimStart().startsWith("--") }
            .joinToString("\n")
        return cleaned.split(";\n")
            .map { it.trim().removeSuffix(";").trim() }
            .filter { it.isNotEmpty() }
    }

    private fun listTables(connection: Connection): List<String> =
        connection.prepareStatement(
            "SELECT table_name FROM information_schema.tables " +
                "WHERE table_schema = current_schema() AND table_type = 'BASE TABLE' ORDER BY table_name",
        ).use { query ->
            query.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getString(1)) }
            }
        }

    private fun tableColumns(connection: Connection, table: String): List<Pair<String, String>> =
        connection.prepareStatement(
            "SELECT column_name, udt_name FROM information_schema.columns " +
                "WHERE table_schema = current_schema() AND table_name = ? ORDER BY ordinal_position",
        ).use { query ->
            query.setString(1, table)
            query.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getString(1) to rs.getString(2)) }
            }
        }

    private fun primaryKeyColumns(connection: Connection, table: String): List<String> =
        connection.prepareStatement(
            """
            SELECT a.attname
            FROM pg_index i
            JOIN pg_class c ON c.oid = i.indrelid
            JOIN pg_namespace n ON n.oid = c.relnamespace
            JOIN LATERAL unnest(i.indkey) WITH ORDINALITY AS k(attnum, ord) ON true
            JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = k.attnum
            WHERE n.nspname = current_schema() AND c.relname = ? AND i.indisprimary
            ORDER BY k.ord
            """.trimIndent(),
        ).use { query ->
            query.setString(1, table)
            query.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getString(1)) }
            }
        }
}
