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

package me.ahoo.wow.clickhouse.query

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ServerException
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.SourceGrant
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies [ClickHouseDatasetRelations] single-flight caching (including [StateRead.Hidden]), query-time error
 * classification (`497` / `60` / `81` / cancellation), and `Flow.catch` collector isolation.
 *
 * Single-flight tests run under `runTest` (single-threaded test scheduler) with explicit [CompletableDeferred] gates,
 * so exact load counts are deterministic without sleeps or scheduling races.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClickHouseDatasetRelationsTest {
    private val cols = listOf(
        ClickHouseColumn("tenant_id", "String"),
        ClickHouseColumn("aggregate_id", "String"),
        ClickHouseColumn("access", "String"),
        ClickHouseColumn("access_owner", "Nullable(String)"),
    )
    private val plainTable = ClickHouseTable("bi", "orders", "MergeTree", cols)
    private val viewTable = ClickHouseTable("bi", "shop__order__state_flat", "View", cols)
    private val stateTable = ClickHouseTable("bi", "shop__order__state", "ReplacingMergeTree", cols)
    private val ttl = Duration.ofSeconds(30)

    private fun dataset(
        table: String = "bi.orders",
        name: DatasetName = DatasetName.of("bi", "orders"),
        bindAccess: Boolean = false,
    ): QueryDataset = QueryDataset.of(name) {
        tenant("tenant_id")
        identity("aggregate_id")
        if (bindAccess) access("shop.order", "aggregate_id")
        storage(WowJson.mapper.createObjectNode().put("table", table))
        field("tenant_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("aggregate_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
    }

    @Test
    fun `callers missing a cold relation together should share one load`() = runTest {
        var loads = 0
        val gate = CompletableDeferred<Unit>()
        val relation = ClickHouseDatasetRelation(plainTable)
        val relations = ClickHouseDatasetRelations(DatasetName.of("bi", "orders"), ttl, { 0L }) {
            loads++
            gate.await()
            relation
        }
        val callers = List(8) { async { relations.get() } }
        runCurrent()
        loads.assert().isEqualTo(1)
        gate.complete(Unit)
        callers.awaitAll().forEach { it.assert().isSameAs(relation) }
        loads.assert().isEqualTo(1)
    }

    @Test
    fun `callers missing an expired relation together should share one load`() = runTest {
        var now = 0L
        var loads = 0
        var gate: CompletableDeferred<Unit>? = null
        val relation = ClickHouseDatasetRelation(plainTable)
        val relations = ClickHouseDatasetRelations(DatasetName.of("bi", "orders"), ttl, { now }) {
            loads++
            gate?.await()
            relation
        }
        relations.get()
        now = ttl.toNanos()
        gate = CompletableDeferred()
        val callers = List(6) { async { relations.get() } }
        runCurrent()
        gate.complete(Unit)
        callers.awaitAll()
        loads.assert().isEqualTo(2)
    }

    @Test
    fun `a failed load should fail its own waiters and not a later caller`() = runTest {
        var loads = 0
        val gate = CompletableDeferred<Unit>()
        val relation = ClickHouseDatasetRelation(plainTable)
        val relations = ClickHouseDatasetRelations(DatasetName.of("bi", "orders"), ttl, { 0L }) {
            loads++
            gate.await()
            check(loads > 1) { "The first load fails." }
            relation
        }
        val callers = List(3) { async { runCatching { relations.get() } } }
        runCurrent()
        gate.complete(Unit)
        callers.awaitAll().forEach { it.exceptionOrNull()?.message.assert().isEqualTo("The first load fails.") }
        loads.assert().isEqualTo(1)
        relations.get().assert().isSameAs(relation)
        loads.assert().isEqualTo(2)
    }

    @Test
    fun `a waiter should take the load over from a cancelled leader`() = runTest {
        var loads = 0
        val gate = CompletableDeferred<Unit>()
        val relation = ClickHouseDatasetRelation(plainTable)
        val relations = ClickHouseDatasetRelations(DatasetName.of("bi", "orders"), ttl, { 0L }) {
            loads++
            gate.await()
            relation
        }
        val leader = async { relations.get() }
        runCurrent()
        val waiter = async { relations.get() }
        runCurrent()
        leader.cancelAndJoin()
        runCurrent()
        loads.assert().isEqualTo(2)
        gate.complete(Unit)
        waiter.await().assert().isSameAs(relation)
    }

    @Test
    fun `a cancelled waiter should load nothing`() = runTest {
        var loads = 0
        val gate = CompletableDeferred<Unit>()
        val relation = ClickHouseDatasetRelation(plainTable)
        val relations = ClickHouseDatasetRelations(DatasetName.of("bi", "orders"), ttl, { 0L }) {
            loads++
            gate.await()
            relation
        }
        val leader = async { relations.get() }
        runCurrent()
        async { relations.get() }.also { runCurrent() }.cancelAndJoin()
        gate.complete(Unit)
        leader.await()
        relations.get()
        loads.assert().isEqualTo(1)
    }

    @Test
    fun `hidden _state is probed once across multiple queries within TTL and refreshes after expiry`() = runTest {
        var now = 0L
        val stateProbes = AtomicInteger(0)
        val ds = dataset(table = "bi.shop__order__state_flat", bindAccess = true)
        val storage = ClickHouseDatasetStorage.of(ds, "bi")
        val access = ClickHouseDatasetAccess(ds, "bi", storage)
        val executor = mockk<ClickHouseExecutor>()
        coEvery { executor.lookupTable("bi", "shop__order__state_flat") } returns ObjectLookup.Present(viewTable)
        coEvery { executor.lookupTable("bi", "shop__order__state") } answers {
            if (stateProbes.incrementAndGet() == 1) ObjectLookup.Hidden else ObjectLookup.Present(stateTable)
        }
        val reader = ClickHouseRelationReader(
            dataset = ds,
            storage = storage,
            executor = executor,
            guard = ClickHouseSinkTableGuard(executor, null),
            access = access,
        )
        val relations = ClickHouseDatasetRelations(ds.name, ttl, { now }, load = reader::read)

        repeat(5) {
            val rel = relations.get()
            rel.access.assert().isEqualTo(StateRead.Hidden("bi", "shop__order__state"))
            rel.hidden.assert().isEqualTo(StateRead.Hidden("bi", "shop__order__state"))
        }
        stateProbes.get().assert().isEqualTo(1)

        now = ttl.toNanos()
        val refreshed = relations.get()
        (refreshed.access as StateRead.Readable).table.assert().isSameAs(stateTable)
        refreshed.hidden.assert().isNull()
        stateProbes.get().assert().isEqualTo(2)
    }

    @Test
    fun `497 target parser extracts bare and quoted identifiers and ignores wildcards`() {
        ClickHouseDatasetRelations.parseAccessDeniedTarget(
            "reader: Not enough privileges. To execute this query, it's necessary to have the grant " +
                "SELECT(id, tenant_id) ON analytics.shop__order__state. (ACCESS_DENIED)",
        ).assert().isEqualTo("analytics" to "shop__order__state")
        ClickHouseDatasetRelations.parseAccessDeniedTarget(
            "reader: Not enough privileges. To execute this query, it's necessary to have the grant " +
                "SELECT(id) ON `my.db`.`weird table`.",
        ).assert().isEqualTo("my.db" to "weird table")
        ClickHouseDatasetRelations.parseAccessDeniedTarget(
            """reader: Not enough privileges. To execute this query, it's necessary to have the grant SELECT ON "db-1"."tbl``2", SELECT ON x.y.""",
        ).assert().isEqualTo("db-1" to "tbl``2")
        ClickHouseDatasetRelations.parseAccessDeniedTarget("have the grant SELECT ON `a``b`.`c\\`d`.")
            .assert().isEqualTo("a`b" to "c`d")
        ClickHouseDatasetRelations.parseAccessDeniedTarget("have the grant SELECT ON `db-1`.plain_tbl.")
            .assert().isEqualTo("db-1" to "plain_tbl")
        ClickHouseDatasetRelations.parseAccessDeniedTarget("have the grant SELECT ON db.*.").assert().isNull()
        ClickHouseDatasetRelations.parseAccessDeniedTarget("have the grant SELECT ON *.*.").assert().isNull()
        ClickHouseDatasetRelations.parseAccessDeniedTarget(
            "ON fake.user: Not enough privileges. To execute this query, it's necessary to have the grant SELECT ON real_db.real_tbl.",
        ).assert().isEqualTo("real_db" to "real_tbl")
        ClickHouseDatasetRelations.parseAccessDeniedTarget("have the grant SELECT ON _DB_1.Tbl_2;")
            .assert().isEqualTo("_DB_1" to "Tbl_2")
        ClickHouseDatasetRelations.parseAccessDeniedTarget("have the grant SELECT ON db.tbl)")
            .assert().isEqualTo("db" to "tbl")
        ClickHouseDatasetRelations.parseAccessDeniedTarget("have the grant SELECT ON db.tbl ")
            .assert().isEqualTo("db" to "tbl")
        ClickHouseDatasetRelations.parseAccessDeniedTarget("have the grant SELECT ON db.tbl")
            .assert().isEqualTo("db" to "tbl")
        listOf(
            "Not enough privileges",
            "ON db.tbl",
            "SELECT ON",
            "JSON db.tbl",
            "ONLY db.tbl",
            "have the grant SELECT ON   ",
            "have the grant SELECT ON db",
            "have the grant SELECT ON `unclosed",
            "have the grant SELECT ON db.`unclosed",
            "have the grant SELECT ON db.tbl()",
            "have the grant SELECT ON ``.tbl",
            "have the grant SELECT ON db.``",
            "have the grant SELECT ON 1db.tbl",
        ).forEach { msg ->
            ClickHouseDatasetRelations.parseAccessDeniedTarget(msg).assert().describedAs(msg).isNull()
        }
        ClickHouseDatasetRelations.parseAccessDeniedTarget(IllegalStateException("no server error")).assert().isNull()
        ClickHouseDatasetRelations.parseAccessDeniedTarget(
            ServerException(ClickHouseFailures.ACCESS_DENIED_CODE, null, 403, "q-null"),
        ).assert().isNull()
    }

    @Test
    fun `497 classification logs inner target then hidden then dataset table and attaches cause when unparsed`(): Unit =
        runBlocking {
            val loads = AtomicInteger(0)
            val dsName = DatasetName.of("bi", "invoker_497_test")
            val relations = ClickHouseDatasetRelations(dsName, ttl) {
                loads.incrementAndGet()
                ClickHouseDatasetRelation(viewTable, backing = StateRead.Hidden("bi", "hidden_state"))
            }
            val used = relations.get()
            loads.get().assert().isEqualTo(1)

            val events = captureUnavailableWarnings {
                val inner = relations.classify(
                    ServerException(
                        ClickHouseFailures.ACCESS_DENIED_CODE,
                        "reader: Not enough privileges. To execute this query, it's necessary to have the grant " +
                            "SELECT(id) ON `inner_db`.`inner_tbl`.",
                        403,
                        "q-497-inner",
                    ),
                    used,
                ) as QueryDatasetUnavailableException
                inner.message.assert().contains("not readable").doesNotContain("inner_db", "inner_tbl")

                val hiddenFallback = relations.classify(
                    ServerException(ClickHouseFailures.ACCESS_DENIED_CODE, "Not enough privileges", 403, "q-497-h"),
                    used,
                ) as QueryDatasetUnavailableException
                hiddenFallback.message.assert().contains("not readable").doesNotContain("hidden_state")

                val wildcardFallback = relations.classify(
                    ServerException(
                        ClickHouseFailures.ACCESS_DENIED_CODE,
                        "reader: Not enough privileges. To execute this query, it's necessary to have the grant " +
                            "REMOTE ON *.*.",
                        403,
                        "q-497-remote",
                    ),
                    ClickHouseDatasetRelation(plainTable),
                ) as QueryDatasetUnavailableException
                wildcardFallback.message.assert().contains("not readable").doesNotContain("orders", "REMOTE")
            }
            loads.get().assert().isEqualTo(1)
            events.first { "[inner_db.inner_tbl]" in it.formattedMessage }.throwableProxy.assert().isNull()
            val hiddenEvent = events.first { "[bi.hidden_state]" in it.formattedMessage }
            hiddenEvent.throwableProxy.assert().isNotNull()
            hiddenEvent.throwableProxy.message.assert().isEqualTo(ServerException::class.java.name)
            val remoteEvent = events.first { "[bi.orders]" in it.formattedMessage }
            remoteEvent.formattedMessage.assert().contains("missing grant: REMOTE ON *.*")
            remoteEvent.throwableProxy.assert().isNotNull()
            remoteEvent.throwableProxy.message.assert().isEqualTo(ServerException::class.java.name)
        }

    @Test
    fun `60 and 81 classify indirect engines as 409 sourceTableMissing, plain tables as original error, and rethrow cancellation`(): Unit =
        runBlocking {
            val err60 = ServerException(ClickHouseFailures.UNKNOWN_TABLE_CODE, "Table does not exist", 404, "q-60")
            val err81 = ServerException(
                ClickHouseFailures.UNKNOWN_DATABASE_CODE,
                "Database does not exist",
                404,
                "q-81",
            )
            val distTable = ClickHouseTable(
                "bi",
                "orders_dist",
                "Distributed",
                cols,
                engineFull = "Distributed('c', 'bi', 'orders_local', id)",
            )
            val mvTable = ClickHouseTable("bi", "orders_mv", "MaterializedView", cols)
            val catalogView = ClickHouseTable("wow_datasets", "ds_bi_orders_v1", "View", cols)

            for (error in listOf(err60, err81)) {
                for (indirect in listOf(catalogView, mvTable, distTable)) {
                    val rel = ClickHouseDatasetRelation(indirect)
                    val relations = ClickHouseDatasetRelations(DatasetName.of("analytics", "indirect_ds"), ttl) { rel }
                    val classified = relations.classify(error, rel) as QueryDatasetUnavailableException
                    classified.message.assert()
                        .contains("source table or database")
                        .doesNotContain(indirect.database, indirect.name)
                }

                val plainRel = ClickHouseDatasetRelation(plainTable)
                val plainRelations = ClickHouseDatasetRelations(DatasetName.of("bi", "plain_60"), ttl) { plainRel }
                plainRelations.classify(error, plainRel).assert().isSameAs(error)
            }

            val rel = ClickHouseDatasetRelation(catalogView)
            val cancelRelations = ClickHouseDatasetRelations(DatasetName.of("bi", "cancel"), ttl) { rel }
            assertThrows<CancellationException> {
                cancelRelations.classify(CancellationException("cancelled"), rel)
            }

            val loads = AtomicInteger(0)
            val other = IllegalStateException("unrelated")
            val otherRelations = ClickHouseDatasetRelations(DatasetName.of("bi", "other"), ttl) {
                loads.incrementAndGet()
                rel
            }
            otherRelations.get()
            otherRelations.classify(other, rel).assert().isSameAs(other)
            loads.get().assert().isEqualTo(1)
        }

    @Test
    fun `60 re-read classifies missing table, missing backing source, genuine FINAL mismatch, and confirmed vs unconfirmed hidden _state`(): Unit =
        runBlocking {
            val err60 = ServerException(ClickHouseFailures.UNKNOWN_TABLE_CODE, "Table does not exist", 404, "q-60")
            val rel = ClickHouseDatasetRelation(viewTable)

            val missingRelations = ClickHouseDatasetRelations(DatasetName.of("bi", "gone"), ttl) {
                throw ClickHouseTableMissingException("bi", "gone")
            }
            missingRelations.classify(err60, rel).assert().isInstanceOf(QuerySchemaUnavailableException::class.java)

            val missingSourceRelations = ClickHouseDatasetRelations(
                DatasetName.of("analytics", "missing_source"),
                ttl
            ) {
                throw QueryDatasetUnavailableException.sourceTableMissing(
                    DatasetName.of("analytics", "missing_source"),
                    "bi",
                    "shop__order__state_flat",
                    missingSource = "bi.shop__order__state",
                )
            }
            val sourceMissing = missingSourceRelations.classify(err60, rel) as QueryDatasetUnavailableException
            sourceMissing.message.assert()
                .contains("source table or database")
                .doesNotContain("bi", "shop__order__state_flat", "shop__order__state")

            val validationRelations = ClickHouseDatasetRelations(DatasetName.of("bi", "bad_final"), ttl) {
                throw QuerySchemaValidationException("backing table uses MergeTree")
            }
            validationRelations.classify(err60, rel).assert().isInstanceOf(QuerySchemaValidationException::class.java)

            val confirmedHiddenRel = ClickHouseDatasetRelation(
                viewTable,
                access = StateRead.Hidden("bi", "shop__order__state", confirmedPresent = true),
            )
            val confirmedHiddenRelations = ClickHouseDatasetRelations(
                DatasetName.of("bi", "confirmed_hidden"),
                ttl,
                isSinkRemoved = { true },
            ) { confirmedHiddenRel }
            val confirmedResult = confirmedHiddenRelations.classify(err60, confirmedHiddenRel) as
                QueryDatasetUnavailableException
            confirmedResult.message.assert()
                .contains("source table or database")
                .doesNotContain("were removed")

            val unconfirmedHiddenRel = ClickHouseDatasetRelation(
                viewTable,
                access = StateRead.Hidden("bi", "shop__order__state", confirmedPresent = false),
            )
            val removedHidden = ClickHouseDatasetRelations(
                DatasetName.of("bi", "unconfirmed_removed"),
                ttl,
                isSinkRemoved = { true },
            ) { unconfirmedHiddenRel }
            (removedHidden.classify(err60, unconfirmedHiddenRel) as QueryDatasetUnavailableException)
                .message.assert().contains("were removed")

            val unreadableHidden = ClickHouseDatasetRelations(
                DatasetName.of("bi", "unconfirmed_unreadable"),
                ttl,
                isSinkRemoved = { false },
            ) { unconfirmedHiddenRel }
            (unreadableHidden.classify(err60, unconfirmedHiddenRel) as QueryDatasetUnavailableException)
                .message.assert().contains("not readable")
        }

    @Test
    fun `stream and aggregate classify ClickHouse errors via Flow catch without misclassifying downstream collector exceptions`(): Unit =
        runBlocking {
            val ds = dataset(table = "bi.orders")
            val storage = ClickHouseDatasetStorage.of(ds, "bi")
            val client = mockk<Client>(relaxed = true) {
                every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                    val body = """{"tenant_id":"t1","aggregate_id":"a1","n":1}""" + "\n"
                    val response = mockk<QueryResponse>(relaxed = true) {
                        every { inputStream } returns ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
                    }
                    CompletableFuture.completedFuture(response)
                }
            }
            val relations = ClickHouseDatasetRelations(ds.name, ttl) { ClickHouseDatasetRelation(plainTable) }
            val backend = ClickHouseDatasetQueryBackend(ds, storage, ClickHouseExecutor(client), relations)
            val schema = ClickHouseQueryFixtures.schema(
                ClickHouseQuerySchemaAdapter(ds, storage, relations),
                ds,
            )

            // Collector throwing a ServerException(497) MUST NOT be turned into 409 QueryDatasetUnavailableException!
            val downstream497 = ServerException(ClickHouseFailures.ACCESS_DENIED_CODE, "collector 497", 403, "c-1")
            val listErr = assertThrows<ServerException> {
                backend.stream(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema)).collect {
                    throw downstream497
                }
            }
            listErr.assert().isSameAs(downstream497)

            val aggErr = assertThrows<ServerException> {
                backend.aggregate(
                    QueryAdmission.Trusted.aggregate(
                        AggregationQuery(metrics = listOf(AggregationMetric.Count("n"))),
                        schema,
                    ),
                    GroupWindow.All,
                ).collect {
                    throw downstream497
                }
            }
            aggErr.assert().isSameAs(downstream497)

            // Access compile with StateRead.NotNeeded throws QueryExecutionException (guardrail).
            val bound = dataset(table = "bi.orders", bindAccess = true)
            val access = ClickHouseDatasetAccess(bound, "bi", storage)
            assertThrows<QueryExecutionException> {
                access.compile(
                    SourceGrant.Trusted,
                    QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema),
                    plainTable,
                    StateRead.NotNeeded,
                    SqlParameters(),
                )
            }
            Unit
        }

    @Test
    fun `negative-caches ClickHouseTableMissingException for a bounded short TTL while still failing closed`() =
        runTest {
            var now = 0L
            var loads = 0
            var created = false
            val relation = ClickHouseDatasetRelation(plainTable)
            val relations = ClickHouseDatasetRelations(DatasetName.of("bi", "orders"), ttl, { now }) {
                loads++
                if (!created) throw ClickHouseTableMissingException("bi", "orders")
                relation
            }

            // Repeated queries within the short negative-cache window all fail closed without re-probing ClickHouse.
            assertThrows<ClickHouseTableMissingException> { relations.get() }
            now = Duration.ofSeconds(1).toNanos()
            assertThrows<ClickHouseTableMissingException> { relations.get() }
            now = Duration.ofSeconds(4).toNanos()
            assertThrows<ClickHouseTableMissingException> { relations.get() }
            loads.assert().isEqualTo(1)

            // Once the bounded short negative TTL expires, the newly created table becomes visible promptly.
            created = true
            now = Duration.ofSeconds(5).toNanos()
            relations.get().assert().isSameAs(relation)
            loads.assert().isEqualTo(2)

            // Zero TTL disables negative caching (preserving immediate cold-start visibility when configured).
            var zeroLoads = 0
            val zeroRelations = ClickHouseDatasetRelations(DatasetName.of("bi", "orders"), Duration.ZERO, { 0L }) {
                zeroLoads++
                throw ClickHouseTableMissingException("bi", "orders")
            }
            assertThrows<ClickHouseTableMissingException> { zeroRelations.get() }
            assertThrows<ClickHouseTableMissingException> { zeroRelations.get() }
            zeroLoads.assert().isEqualTo(2)
        }

    @Test
    fun `callers finding a table missing together share one load, cold and once its negative TTL expires`() = runTest {
        var now = 0L
        var loads = 0
        var gate = CompletableDeferred<Unit>()
        val relations = ClickHouseDatasetRelations(DatasetName.of("bi", "orders"), ttl, { now }) {
            loads++
            gate.await()
            throw ClickHouseTableMissingException("bi", "orders")
        }

        suspend fun askTogether() {
            val callers = List(6) { async { runCatching { relations.get() } } }
            runCurrent()
            gate.complete(Unit)
            callers.awaitAll().forEach {
                it.exceptionOrNull().assert().isInstanceOf(ClickHouseTableMissingException::class.java)
            }
        }
        askTogether()
        loads.assert().isEqualTo(1)

        now = ClickHouseDatasetRelations.DEFAULT_MISSING_TTL.toNanos()
        gate = CompletableDeferred()
        askTogether()
        loads.assert().isEqualTo(2)
    }

    @Test
    fun `an unknown table re-probes at once within the negative TTL, and no other failure is remembered`() = runTest {
        var loads = 0
        var failure: Exception? = null
        val relation = ClickHouseDatasetRelation(plainTable)
        val name = DatasetName.of("bi", "orders")
        val relations = ClickHouseDatasetRelations(name, ttl, { 0L }) {
            loads++
            failure?.let { throw it }
            relation
        }
        val err60 = ServerException(ClickHouseFailures.UNKNOWN_TABLE_CODE, "Table does not exist", 404, "q-60")
        relations.get()

        // The table is gone: classify() reads it again whatever is cached, and what it found is remembered.
        failure = ClickHouseTableMissingException("bi", "orders")
        relations.classify(err60, relation).assert().isInstanceOf(QuerySchemaUnavailableException::class.java)
        assertThrows<ClickHouseTableMissingException> { relations.get() }
        loads.assert().isEqualTo(2)

        // Created again: a query that raced the creation sees the table at once, without waiting for the negative TTL.
        failure = null
        relations.classify(err60, relation).assert().isSameAs(err60)
        relations.get().assert().isSameAs(relation)
        loads.assert().isEqualTo(3)

        listOf(
            IllegalStateException("not ready"),
            QueryDatasetUnavailableException.sourceTableMissing(name, "bi", "orders"),
        ).forEach { other ->
            var failedLoads = 0
            val failing = ClickHouseDatasetRelations(name, ttl, { 0L }) {
                failedLoads++
                throw other
            }
            repeat(2) { runCatching { failing.get() }.exceptionOrNull().assert().isInstanceOf(other.javaClass) }
            failedLoads.assert().isEqualTo(2)
        }
    }

    @Test
    fun `a missing table is remembered for the TTL given, an answer once reloaded, and never for a negative one`() =
        runTest {
            var now = 0L
            var loads = 0
            val name = DatasetName.of("bi", "orders")

            // The clock moves past this TTL between a load and its answer: the call still ends after one reload.
            val brief = ClickHouseDatasetRelations(
                name,
                ttl,
                clock = { now.also { now += 10 } },
                missingTtl = Duration.ofNanos(1),
            ) {
                loads++
                throw ClickHouseTableMissingException("bi", "orders")
            }
            assertThrows<ClickHouseTableMissingException> { brief.get() }
            loads.assert().isEqualTo(2)

            assertThrows<IllegalArgumentException> {
                ClickHouseDatasetRelations(name, ttl, missingTtl = Duration.ofSeconds(-1)) {
                    ClickHouseDatasetRelation(plainTable)
                }
            }
        }

    private suspend fun captureUnavailableWarnings(block: suspend () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(QueryDatasetUnavailableException::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }
    }
}
