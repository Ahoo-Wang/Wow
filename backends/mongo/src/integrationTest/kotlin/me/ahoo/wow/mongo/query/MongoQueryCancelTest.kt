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

package me.ahoo.wow.mongo.query

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.client.MongoDatabase
import com.mongodb.event.ConnectionCheckedInEvent
import com.mongodb.event.ConnectionCheckedOutEvent
import com.mongodb.event.ConnectionPoolListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.error.QueryStorageUnavailableException
import me.ahoo.wow.query.error.QueryTimeoutException
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.junit.jupiter.api.Test
import org.testcontainers.mongodb.MongoDBContainer
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

/**
 * Queries and schema reads on MongoDB end at their budget or when their caller leaves even when the server stops
 * answering, closing and returning their connection to the pool (#10642).
 */
class MongoQueryCancelTest {
    @Test
    fun `snapshot, event and schema reads end at budget or cancel on a paused server and give connections back`(): Unit =
        runBlocking {
            val mongo = WowContainers.newMongo().also { it.start() }
            val inUse = AtomicInteger()
            val client = newClient(mongo.replicaSetUrl, inUse)
            try {
                val type = AggregateType(CONTEXT, "order")
                seed(client, type)
                val snapshotBinding = checkNotNull(
                    MongoSnapshotQueryStorage(
                        client,
                        DATABASE,
                        CONTEXT,
                        options = MongoQueryOptions(fetchSize = FETCH_SIZE),
                        operationTimeout = OPERATION_TIMEOUT,
                    ).binding(type),
                )
                val snapshotSchema = QueryFixtures.schema(type, snapshotBinding.storage)
                val eventBinding = checkNotNull(
                    MongoEventQueryStorage(
                        client,
                        DATABASE,
                        CONTEXT,
                        options = MongoQueryOptions(fetchSize = FETCH_SIZE),
                        partitions = { PARTITIONS },
                    ).binding(type),
                )
                val eventSchema = eventSchema(type, eventBinding.storage)
                val admin = client.getDatabase("admin")

                // Healthy server: cancelling a multi-batch stream sends killCursors and leaves no open server cursor.
                val cursorsBefore = openCursors(admin)
                snapshotBinding.backend.list(
                    QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), snapshotSchema),
                ).first()
                eventually("killCursors") { openCursors(admin) <= cursorsBefore }
                eventually("pool idle") { inUse.get() == 0 }

                // Each paused row warms a live connection first and asserts that a connection is checked out in flight.
                assertAllShapes(mongo, admin, snapshotBinding.backend, snapshotSchema, inUse, "snapshot")
                assertAllShapes(mongo, admin, eventBinding.backend, eventSchema, inUse, "events")
                assertSchemaReadEnds(mongo, admin, type, snapshotBinding.storage, inUse)

                // Mid-stream pause: after batch 1, pausing before batch 2 ends on budget and cancel without blocking.
                assertMidStreamPause(mongo, snapshotBinding.backend, snapshotSchema, inUse, byBudget = true)
                assertMidStreamPause(mongo, snapshotBinding.backend, snapshotSchema, inUse, byBudget = false)

                // Back online, both backends and schema read work again.
                snapshotBinding.backend.countBounded(
                    QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), snapshotSchema),
                ).count.assert().isEqualTo(ROWS.toLong())
                eventBinding.backend.countBounded(
                    QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), eventSchema),
                ).count.assert().isEqualTo(ROWS.toLong())
                QueryFixtures.schema(type, snapshotBinding.storage).provisional.assert().isFalse()
            } finally {
                client.close()
                mongo.stop()
            }
        }

    private fun newClient(url: String, inUse: AtomicInteger): MongoClient = MongoClients.create(
        MongoClientSettings.builder()
            .applyConnectionString(ConnectionString(url))
            .applyToConnectionPoolSettings {
                it.addConnectionPoolListener(
                    object : ConnectionPoolListener {
                        override fun connectionCheckedOut(event: ConnectionCheckedOutEvent) {
                            inUse.incrementAndGet()
                        }

                        override fun connectionCheckedIn(event: ConnectionCheckedInEvent) {
                            inUse.decrementAndGet()
                        }
                    },
                )
            }
            .build(),
    )

    private suspend fun seed(client: MongoClient, type: AggregateType) {
        val snapshots = MongoSnapshotStore(client, DATABASE, CONTEXT).also { it.createCollection(type.name) }
        repeat(ROWS) { index ->
            snapshots.save(QueryFixtures.snapshot(type, "o-$index", """{"status":"NEW","amount":$index}"""))
                .written.assert().isTrue()
        }
        val log = MongoEventLog(client, DATABASE, CONTEXT, PARTITIONS).also {
            it.createSchema()
            it.createCollection(type.name)
        }
        repeat(ROWS) { index ->
            val outcome = log.append(
                EventStreamRecord(
                    ref = type.ref("tenant", "o-$index"),
                    version = 1,
                    commandId = "c-$index",
                    requestId = "r-$index",
                    commandType = "$CONTEXT.order.Create",
                    commitTime = index.toLong(),
                    events = listOf(EventRecord("$CONTEXT.order.Created", 1, "{}")),
                    scope = Scope.NONE,
                ),
            )
            (outcome is AppendOutcome.Committed).assert().isTrue()
        }
    }

    private suspend fun eventSchema(type: AggregateType, adapter: QueryStorageAdapter): QueryModelSchema {
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    CONTEXT,
                    aggregates = listOf(
                        AggregateManifest(type.name, state = StateManifest(Manifest.schemaRef("it.S"))),
                    ),
                ),
            ),
            defs = mapOf("it.S" to mapOf("type" to "object")),
        )
        return QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
            .compile(QuerySchemaContext(QueryModelRef.Events(type)), adapter)
            .schema()
    }

    private suspend fun assertAllShapes(
        mongo: MongoDBContainer,
        admin: MongoDatabase,
        backend: QueryBackend,
        schema: QueryModelSchema,
        inUse: AtomicInteger,
        label: String,
    ) {
        val shapes: List<Pair<String, suspend (Duration?) -> Unit>> = listOf(
            "list" to { timeout ->
                backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema).withTimeout(timeout))
                    .toList()
            },
            "paged" to { timeout ->
                backend.paged(
                    QueryAdmission.Trusted.paged(PagedQuery(MatchAllFilter, total = TotalMode.EXACT), schema)
                        .withTimeout(timeout),
                )
            },
            "cursor" to { timeout ->
                backend.cursor(
                    QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, size = 2), schema).withTimeout(timeout),
                )
            },
            "count" to { timeout ->
                backend.countBounded(
                    QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), schema).withTimeout(timeout),
                )
            },
            "aggregate" to { timeout ->
                backend.aggregate(
                    QueryAdmission.Trusted.aggregate(
                        AggregationQuery(MatchAllFilter, metrics = listOf(AggregationMetric.Count("count"))),
                        schema,
                    ).withTimeout(timeout),
                ).toList()
            },
        )
        val budget = BUDGET.toJavaDuration()
        for ((shape, run) in shapes) {
            whilePausedAfterWarm(mongo, admin, inUse) {
                val started = TimeSource.Monotonic.markNow()
                val call = CoroutineScope(Dispatchers.Default).async { run(budget) }
                eventually("$label $shape budget checked out") { inUse.get() >= 1 }
                val error = runCatching { call.await() }.exceptionOrNull()
                started.elapsedNow().assert().describedAs("$label $shape budget").isLessThan(MAX_WAIT)
                (error is QueryTimeoutException).assert().describedAs("$label $shape budget: $error").isTrue()
                (error as QueryTimeoutException).timeout.assert().isEqualTo(budget)
                eventually("$label $shape budget connection") { inUse.get() == 0 }
            }

            // Budget 0 (null timeout) ends at once when the caller cancels.
            whilePausedAfterWarm(mongo, admin, inUse) {
                val cancelStarted = TimeSource.Monotonic.markNow()
                val call = CoroutineScope(Dispatchers.Default).async { run(null) }
                eventually("$label $shape cancel checked out") { inUse.get() >= 1 }
                delay(GIVE_UP)
                call.cancel()
                val cancelError = runCatching { call.await() }.exceptionOrNull()
                cancelStarted.elapsedNow().assert().describedAs("$label $shape cancel").isLessThan(MAX_WAIT)
                (cancelError is CancellationException)
                    .assert()
                    .describedAs("$label $shape cancel: $cancelError")
                    .isTrue()
                eventually("$label $shape cancel connection") { inUse.get() == 0 }
            }
        }
    }

    private suspend fun assertSchemaReadEnds(
        mongo: MongoDBContainer,
        admin: MongoDatabase,
        type: AggregateType,
        adapter: QueryStorageAdapter,
        inUse: AtomicInteger,
    ) {
        whilePausedAfterWarm(mongo, admin, inUse) {
            val started = TimeSource.Monotonic.markNow()
            val call = CoroutineScope(Dispatchers.Default).async { QueryFixtures.schema(type, adapter) }
            eventually("schema timeout checked out") { inUse.get() >= 1 }
            val error = runCatching { call.await() }.exceptionOrNull()
            started.elapsedNow().assert().describedAs("schema operation-timeout").isLessThan(MAX_WAIT)
            (error is QueryStorageUnavailableException).assert().describedAs("schema timeout: $error").isTrue()
            eventually("schema timeout connection") { inUse.get() == 0 }
        }

        whilePausedAfterWarm(mongo, admin, inUse) {
            val cancelStarted = TimeSource.Monotonic.markNow()
            val call = CoroutineScope(Dispatchers.Default).async { QueryFixtures.schema(type, adapter) }
            eventually("schema cancel checked out") { inUse.get() >= 1 }
            delay(CANCEL_BEFORE_TIMEOUT)
            call.cancel()
            val cancelError = runCatching { call.await() }.exceptionOrNull()
            cancelStarted.elapsedNow().assert().describedAs("schema cancel").isLessThan(MAX_WAIT)
            (cancelError is CancellationException).assert().describedAs("schema cancel: $cancelError").isTrue()
            eventually("schema cancel connection") { inUse.get() == 0 }
        }
    }

    private suspend fun assertMidStreamPause(
        mongo: MongoDBContainer,
        backend: QueryBackend,
        schema: QueryModelSchema,
        inUse: AtomicInteger,
        byBudget: Boolean,
    ) {
        val timeout = if (byBudget) BUDGET.toJavaDuration() else null
        val query = QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema).withTimeout(timeout)
        var paused = false
        val watchdog = CoroutineScope(Dispatchers.IO).launch {
            delay(WATCHDOG)
            if (paused) runCatching { mongo.dockerClient.unpauseContainerCmd(mongo.containerId).exec() }
        }
        try {
            var seen = 0
            val pausedAt = AtomicReference<TimeSource.Monotonic.ValueTimeMark?>(null)
            val call = CoroutineScope(Dispatchers.Default).async {
                backend.list(query).collect {
                    seen++
                    if (seen == 1) {
                        mongo.dockerClient.pauseContainerCmd(mongo.containerId).exec()
                        paused = true
                        pausedAt.set(TimeSource.Monotonic.markNow())
                    }
                }
            }
            eventually("first row delivered") { pausedAt.get() != null }
            eventually("mid-stream getMore checked out") { inUse.get() >= 1 }
            if (!byBudget) {
                delay(GIVE_UP)
                call.cancel()
            }
            val error = runCatching { call.await() }.exceptionOrNull()
            // Must return without stacking the 500ms synchronous closeCursor wait on top of the budget/cancel.
            checkNotNull(pausedAt.get()).elapsedNow().assert()
                .describedAs("mid-stream byBudget=$byBudget")
                .isLessThan(MID_STREAM_MAX_WAIT)
            seen.assert().isGreaterThanOrEqualTo(1)
            if (byBudget) {
                (error is QueryTimeoutException).assert().describedAs("mid-stream budget: $error").isTrue()
            } else {
                (error is CancellationException).assert().describedAs("mid-stream cancel: $error").isTrue()
            }
            eventually("mid-stream connection") { inUse.get() == 0 }
        } finally {
            watchdog.cancel()
            if (paused) runCatching { mongo.dockerClient.unpauseContainerCmd(mongo.containerId).exec() }
        }
    }

    private suspend fun whilePausedAfterWarm(
        mongo: MongoDBContainer,
        admin: MongoDatabase,
        inUse: AtomicInteger,
        block: suspend () -> Unit,
    ) {
        admin.runCommand(Document("ping", 1))
        eventually("warm connection idle") { inUse.get() == 0 }
        mongo.dockerClient.pauseContainerCmd(mongo.containerId).exec()
        val watchdog = CoroutineScope(Dispatchers.IO).launch {
            delay(WATCHDOG)
            runCatching { mongo.dockerClient.unpauseContainerCmd(mongo.containerId).exec() }
        }
        try {
            block()
        } finally {
            watchdog.cancel()
            runCatching { mongo.dockerClient.unpauseContainerCmd(mongo.containerId).exec() }
        }
    }

    private fun openCursors(admin: MongoDatabase): Long {
        val metrics = admin.runCommand(Document("serverStatus", 1))
            .get("metrics", Document::class.java)
            .get("cursor", Document::class.java)
            .get("open", Document::class.java)
        return (metrics["total"] as Number).toLong()
    }

    private fun eventually(label: String = "condition", condition: () -> Boolean) {
        val started = TimeSource.Monotonic.markNow()
        while (!condition()) {
            check(started.elapsedNow() < MAX_WAIT) { "Not reached in time: $label." }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private companion object {
        const val CONTEXT = "query_cancel"
        const val DATABASE = "query_cancel"
        const val PARTITIONS = 2
        const val ROWS = 10
        const val FETCH_SIZE = 2
        val BUDGET = 500.milliseconds
        val OPERATION_TIMEOUT = 500.milliseconds
        val GIVE_UP = 200.milliseconds
        val CANCEL_BEFORE_TIMEOUT = 150.milliseconds
        val MID_STREAM_MAX_WAIT = 900.milliseconds
        val MAX_WAIT = 2.seconds
        val WATCHDOG = 10.seconds
        const val POLL_MILLIS = 20L
    }
}
