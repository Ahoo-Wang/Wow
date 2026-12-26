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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.clickhouse.sink.ClickHouseSink
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkIntegrationTest
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkOptions
import me.ahoo.wow.clickhouse.sink.ClickHouseSinks
import me.ahoo.wow.clickhouse.sink.ClientStatements
import me.ahoo.wow.clickhouse.sink.SinkFixtures
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.policy.OwnerRestrictions
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ScopeQueryPolicy
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.time.Instant

/**
 * A `_state_flat` view the 6.4b Sink writes, declared as a dataset (decision D145): the system columns are its scope,
 * identity and event time, the state's top-level scalars its fields, and its decimals stay exact (D122).
 */
class StateFlatDatasetTest {
    private val database = "wow_flat"
    private val factory = ClickHouseDatasetBindings(
        ClickHouseContainers.client,
        ClickHouseDatasetOptions(database = database),
    )

    private val dataset = QueryDataset.of(AggregateType("shop", "orders")) {
        tenant("tenant_id")
        owner("owner_id")
        space("space_id")
        identity("id")
        eventTime("commit_time")
        storage(WowJson.mapper.createObjectNode().put("table", "shop__order__state_flat"))
        listOf("id", "tenant_id", "aggregate_id", "owner_id", "space_id", "status").forEach { name ->
            field(name) {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
        field("note") { types(QueryValueType.STRING) }
        listOf("version", "quantity").forEach { name ->
            field(name) {
                types(QueryValueType.INTEGER)
                nullable(false)
            }
        }
        listOf("total", "price", "rate").forEach { name ->
            field(name) {
                types(QueryValueType.DECIMAL)
                nullable(false)
            }
        }
        field("discount") { types(QueryValueType.DECIMAL) }
        listOf("deleted", "paid").forEach { name ->
            field(name) {
                types(QueryValueType.BOOLEAN)
                nullable(false)
            }
        }
        field("commit_time") {
            types(QueryValueType.STRING)
            semantic(Temporal.Date)
            nullable(false)
        }
    }

    private suspend fun target(manifest: Manifest = SinkFixtures.MANIFEST): DatasetTarget {
        ClickHouseContainers.execute("DROP DATABASE IF EXISTS $database")
        ClickHouseContainers.execute("CREATE DATABASE $database")
        val sink = ClickHouseSinks(
            ClientStatements(ClickHouseSinkIntegrationTest.client),
            manifest,
            ClickHouseSinkOptions(database = database)
        )
            .sinkOf("shop", "order")
        sink.write(listOf(SinkFixtures.recordOf(version = 1)))
        sink.write(listOf(SinkFixtures.recordOf(version = 2, state = SinkFixtures.stateOf(2, total = "99.90"))))
        sink.write(
            listOf(
                SinkFixtures.recordOf(id = "order-2", state = SinkFixtures.stateOf(1, total = "0.10"))
                    .copyWith(scope = Scope("owner-2", "space-1")),
            ),
        )
        sink.write(
            listOf(
                SinkFixtures.recordOf(
                    id = "order-3",
                    tenantId = "tenant-2",
                    state = SinkFixtures.stateOf(1, total = "5.55")
                )
            ),
        )
        return DatasetTarget(dataset, factory)
    }

    @Test
    fun `the flat view should be served as a dataset with exact decimals`(): Unit = runBlocking {
        val target = target()
        val schema = target.schema()
        val rows = target.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(
                    MatchAllFilter,
                    projection = Projection(
                        include = listOf(QueryField("aggregate_id"), QueryField("total"), QueryField("version"))
                    ),
                    sort = listOf(Sort(QueryField("total"), Sort.Direction.DESC)),
                ),
                schema,
            ),
        ).toList()
        rows.map { it.get("aggregate_id").stringValue() }.assert().containsExactly("order-1", "order-3", "order-2")
        rows.map { it.get("total").decimalValue() }.assert()
            .containsExactly(BigDecimal("99.9"), BigDecimal("5.55"), BigDecimal("0.1"))
        rows.first().get("version").longValue().assert().isEqualTo(2L)
        rows.first().propertyNames().assert().containsExactlyInAnyOrder("aggregate_id", "total", "version")

        target.backend.countBounded(QueryAdmission.Trusted.count(CountQuery(TenantIdFilter("tenant-1")), schema))
            .count.assert().isEqualTo(2L)
        val since = Instant.ofEpochMilli(1_760_000_000_125L).toString()
        target.backend.list(
            QueryAdmission.Trusted.list(ListQuery(GreaterThanOrEqualFilter(QueryField("commit_time"), since)), schema),
        ).toList().map { it.get("id").stringValue() }.assert().containsExactly("shop.order/tenant-1/order-1@2")

        val sums = target.backend.aggregate(
            QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("tenant_id"), "tenant")),
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField("total")),
                            "gmv"
                        ),
                        AggregationMetric.Count("orders"),
                    ),
                ),
                schema,
            ),
        ).toList()
        sums.map { it.get("tenant").stringValue() }.assert().containsExactly("tenant-1", "tenant-2")
        sums.map { it.get("gmv").decimalValue() }.assert().containsExactly(BigDecimal("100"), BigDecimal("5.55"))
    }

    @Test
    fun `the gateway should restrict the flat view to the caller's tenant, owner and space`(): Unit = runBlocking {
        val target = target()
        val gateways = DatasetQueryGateways.of(
            target.datasets,
            target.catalog,
            factory,
            policies = listOf(
                ScopeQueryPolicy(ownerships = QueryOwnership.OWNERS, restrictions = OwnerRestrictions.BY_OWNERSHIP)
            )
        )
        val gateway = checkNotNull(gateways[dataset.name])
        val owner2 =
            QueryCaller(Caller(tenantId = "tenant-1", scope = Scope("owner-2", "space-1")), entry = QueryEntry.HTTP)
        gateway.list(ListQuery(MatchAllFilter, limit = 10), owner2).toList()
            .map { it.get("aggregate_id").stringValue() }
            .assert().containsExactly("order-2")
        val tenant1 = QueryCaller(Caller(tenantId = "tenant-1", tenantLevel = true), entry = QueryEntry.HTTP)
        gateway.count(CountQuery(MatchAllFilter), tenant1).count
            .assert().isEqualTo(2L)
        val unstated = QueryCaller(Caller(tenantId = "tenant-1", subject = "guest"), entry = QueryEntry.HTTP)
        gateway.count(CountQuery(MatchAllFilter), unstated).count
            .assert().isEqualTo(0L)
        val tenant2 = QueryCaller(Caller(tenantId = "tenant-2", scope = Scope("owner-2")), entry = QueryEntry.HTTP)
        gateway.count(CountQuery(MatchAllFilter), tenant2)
            .count.assert().isEqualTo(0L)
    }

    @Test
    fun `a flat column the state marks sensitive should be masked and not compared, though undeclared`(): Unit =
        runBlocking {
            // The order's status CONFIDENTIAL in its state; the dataset declares it as any other column.
            @Suppress("UNCHECKED_CAST")
            val properties = SinkFixtures.ORDER_STATE_SCHEMA.getValue("properties") as Map<String, Any?>
            val status = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))
            val state = SinkFixtures.ORDER_STATE_SCHEMA + ("properties" to properties + ("status" to status))
            val manifest = SinkFixtures.MANIFEST.copyWith(defs = mapOf("OrderState" to state))
            target(manifest)
            val bindings = ClickHouseDatasetBindings(
                ClickHouseContainers.client,
                ClickHouseDatasetOptions(database = database),
                ClickHouseDatasetSources(manifest, database),
            )
            val engine = QueryEngine.Builder(manifest).datasets(QueryDatasets(listOf(dataset)), bindings).build()
            val gateway = checkNotNull(engine.datasets[dataset.name])
            gateway.list(ListQuery(MatchAllFilter, limit = 10), QueryCaller.IN_PROCESS).toList()
                .map { it.get("status").stringValue() }.assert().isNotEmpty().containsOnly("*******")
            assertThrows<QuerySchemaValidationException> {
                gateway.count(CountQuery(EqualFilter(QueryField("status"), "CREATED")), QueryCaller.IN_PROCESS)
            }
        }

    @Test
    fun `a cursor should walk the flat view by its event time`(): Unit = runBlocking {
        val target = target()
        val schema = target.schema()
        val ids = mutableListOf<String>()
        var cursor: String? = null
        do {
            val query = CursorQuery(
                MatchAllFilter,
                sort = listOf(
                    Sort(QueryField("commit_time"), Sort.Direction.DESC),
                    Sort(QueryField("id"), Sort.Direction.ASC)
                ),
                size = 2,
                cursor = cursor,
            )
            val page = target.backend.cursor(QueryAdmission.Trusted.cursor(query, schema))
            ids += page.list.map { it.get("aggregate_id").stringValue() }
            cursor = page.nextCursor
        } while (cursor != null && ids.size < 10)
        ids.assert().containsExactly("order-1", "order-2", "order-3")
    }

    @Test
    fun `running the CREATE OR REPLACE VIEW statement from the superseded warning restores note reads and clears health`(): Unit =
        runBlocking {
            val rollbackDb = "wow_flat_rollback"
            ClickHouseContainers.execute("DROP DATABASE IF EXISTS $rollbackDb")
            ClickHouseContainers.execute("CREATE DATABASE $rollbackDb")
            val statements = ClientStatements(ClickHouseSinkIntegrationTest.client)
            val options = ClickHouseSinkOptions(database = rollbackDb)
            val notedState = SinkFixtures.stateOf(1).replace(""""note":null""", """"note":"rush"""")
            ClickHouseSinks(statements, SinkFixtures.MANIFEST, options)
                .sinkOf("shop", "order")
                .write(listOf(SinkFixtures.recordOf(version = 1, state = notedState)))

            // v2 drops `note` from the state schema and replaces `_state_flat`.
            @Suppress("UNCHECKED_CAST")
            val properties = SinkFixtures.ORDER_STATE_SCHEMA["properties"] as Map<String, Any?>
            val v2Manifest = SinkFixtures.MANIFEST.copyWith(
                defs = mapOf("OrderState" to SinkFixtures.ORDER_STATE_SCHEMA + ("properties" to (properties - "note"))),
            )
            ClickHouseSinks(statements, v2Manifest, options).sinkOf("shop", "order").prepare()

            // Roll back to v1: sink reports missing `note` in health and logs the exact CREATE OR REPLACE VIEW repair.
            val rolledBack = ClickHouseSinks(statements, SinkFixtures.MANIFEST, options).sinkOf("shop", "order")
            val warnings = captureSinkWarnings { rolledBack.prepare() }

            @Suppress("UNCHECKED_CAST")
            val flatView = rolledBack.healthIssues()[ClickHouseSink.FLAT_VIEW_ISSUE] as Map<String, Any?>
            flatView["view"].assert().isEqualTo("$rollbackDb.shop__order__state_flat")
            @Suppress("UNCHECKED_CAST")
            (flatView["missingColumns"] as List<String>).assert().containsExactly("note")

            val warning = warnings.first { "CREATE OR REPLACE VIEW" in it }
            val repairSql = warning.substring(warning.indexOf("CREATE OR REPLACE VIEW"))
            repairSql.assert().doesNotContain("DROP VIEW")

            // Execute the exact statement from the warning log, verify `note` reads again, and recheck health.
            ClickHouseContainers.execute(repairSql)
            val repairedTarget = DatasetTarget(
                dataset,
                ClickHouseDatasetBindings(ClickHouseContainers.client, ClickHouseDatasetOptions(database = rollbackDb)),
            )
            val rows = repairedTarget.backend.list(
                QueryAdmission.Trusted.list(
                    ListQuery(MatchAllFilter, projection = Projection(include = listOf(QueryField("note")))),
                    repairedTarget.schema(),
                ),
            ).toList()
            rows.single().get("note").stringValue().assert().isEqualTo("rush")

            val nextCheck = ClickHouseSinks(statements, SinkFixtures.MANIFEST, options).sinkOf("shop", "order")
            nextCheck.prepare()
            nextCheck.healthIssues().assert().isEmpty()
            ClickHouseContainers.execute("DROP DATABASE IF EXISTS $rollbackDb")
        }

    private suspend fun captureSinkWarnings(block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger("me.ahoo.wow.clickhouse.sink") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }
}
