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

package me.ahoo.wow.analytics.catalog.server

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.query.GenericRecord
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceRevised
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompilation
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompiler
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.TimeUnit

/**
 * The compiled views on a ClickHouse server (decision D259 7.2b-2): a wide table over a Wow table that merges its
 * rows, an analyst's table and a shared dimension creates as one view per version, reads each row's latest
 * state, keeps the left join's empty side `NULL`, reads values inside the JSON state, and applies its filters.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetViewIntegrationTest {
    private val container = WowContainers.clickHouse
    private val client: Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .build()

    init {
        listOf(DATABASE, DatasetCompiler.DEFAULT_DATABASE).forEach {
            execute("DROP DATABASE IF EXISTS $it")
            execute("CREATE DATABASE $it")
        }
        execute(
            "CREATE TABLE $DATABASE.shop__member__state (id String, tenant_id String, owner_id String, version UInt32, " +
                "state String) ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, id)",
        )
        execute(
            "CREATE TABLE $DATABASE.orders (tenant String, id String, member_id String, region String, " +
                "amount Decimal(18, 2), placed_at DateTime64(3, 'UTC')) ENGINE = MergeTree ORDER BY (tenant, id)",
        )
        execute("CREATE TABLE $DATABASE.regions (code String, name String) ENGINE = MergeTree ORDER BY code")
        execute(
            "INSERT INTO $DATABASE.shop__member__state VALUES " +
                "('m1', 't1', 'u1', 1, '{\"customer\":{\"phone\":\"13800000000\",\"name\":\"Old\"}}'), " +
                "('m1', 't1', 'u1', 2, '{\"customer\":{\"phone\":\"13900000000\",\"name\":\"Ann\"}}'), " +
                "('m1', 't2', 'u2', 1, '{\"customer\":{\"phone\":\"13700000000\",\"name\":\"Other tenant\"}}')",
        )
        execute(
            "INSERT INTO $DATABASE.orders VALUES ('t1', 'o1', 'm1', 'n', 10.50, '2026-10-03 10:00:00'), " +
                "('t1', 'o2', 'nobody', 's', 3.00, '2026-09-30 23:00:00'), ('t1', 'o3', 'm1', 'n', 0, '2026-10-01 00:00:00')",
        )
        execute("INSERT INTO $DATABASE.regions VALUES ('n', 'North'), ('s', 'South')")
    }

    @AfterAll
    fun close() {
        client.close()
    }

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    @Test
    fun `a compiled view should serve the wide table's rows`() {
        val compiled = DatasetCompiler.compile(DEFINITION, SOURCES, "shop", "orders", 1)
        val artifact = (compiled as DatasetCompilation.Compiled).artifact
        execute(artifact.ddl)
        // A view per version: a second one leaves the first in place, and a replaced one is the new definition.
        val second = DatasetCompiler.compile(DEFINITION, SOURCES, "shop", "orders", 2) as DatasetCompilation.Compiled
        execute(second.artifact.ddl)
        execute(artifact.ddl)
        client.queryAll("SELECT name FROM system.tables WHERE database = '${artifact.database}' ORDER BY name")
            .map { it.getString("name") }
            .assert().containsExactly("ds_shop_orders_7458f44cdb_v1", "ds_shop_orders_7458f44cdb_v2")

        val rows = client.queryAll("SELECT * FROM ${artifact.database}.${artifact.view} ORDER BY order_id")
        rows.map { it.getString("order_id") }.assert().containsExactly("o1", "o2")
        val first = rows[0]
        first.getString("tenant_id").assert().isEqualTo("t1")
        first.getString("member_name").assert().isEqualTo("Ann")
        first.getString("member_phone").assert().isEqualTo("13900000000")
        first.getString("region").assert().isEqualTo("North")
        first.getString("month").assert().startsWith("2026-10-01")
        first.getString("big").assert().isEqualTo("1")
        // The left join's empty side is NULL, not the type's default.
        rows[1].hasValue("member_name").assert().isFalse()
        rows[1].getString("region").assert().isEqualTo("South")
    }

    /**
     * A tenant's query of a view reads its merged (`FINAL`) source by that source's tenant key: the server carries the
     * view's tenant condition through the join into the source's subquery (ClickHouse 25.3 and later; 24.8 reads the
     * whole source). The plan, not the rows, shows it, so a server that stops doing it fails here.
     */
    @Test
    fun `a tenant's query should read a merged source by its tenant key`() {
        val compiled = DatasetCompiler.compile(DEFINITION, SOURCES, "shop", "orders", 3) as DatasetCompilation.Compiled
        val artifact = compiled.artifact
        execute(artifact.ddl)
        val plan = client.queryAll(
            "EXPLAIN indexes = 1 SELECT * FROM ${artifact.database}.${artifact.view} WHERE tenant_id = 't1'",
        ).map { it.getString("explain").trim() }
        val merged = plan.dropWhile { it != "ReadFromMergeTree ($DATABASE.shop__member__state)" }.drop(1)
            .takeWhile { !it.startsWith("ReadFromMergeTree") }
        merged.assert().describedAs(plan.joinToString("\n")).contains("PrimaryKey")
            .anyMatch { it.startsWith("Condition:") && "tenant_id" in it }
    }

    private fun prepareUnnestRollupSources(): Pair<String, Pair<String, Map<String, SourceState>>> {
        execute(
            "CREATE TABLE $DATABASE.shop__order_adv__state (id String, tenant_id String, version UInt32, state String) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, id)",
        )
        execute(
            "CREATE TABLE $DATABASE.order_payments (tenant String, order_id String, status String, paid Decimal(18, 2)) " +
                "ENGINE = MergeTree ORDER BY (tenant, order_id)",
        )
        execute(
            "INSERT INTO $DATABASE.shop__order_adv__state VALUES " +
                "('o1', 't1', 1, '{\"items\":[{\"sku\":\"SKU-A\",\"qty\":\"2\"},{\"sku\":\"SKU-B\",\"qty\":\"1\"}]}'), " +
                "('o2', 't1', 1, '{\"items\":[]}')",
        )
        execute(
            "INSERT INTO $DATABASE.order_payments VALUES " +
                "('t1', 'o1', 'PAID', 6.00), ('t1', 'o1', 'PAID', 4.50), ('t1', 'o1', 'VOID', 99.00)",
        )
        val orderAdvId = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "shop__order_adv__state")
        val payId = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "order_payments")
        val advCols = listOf(
            SourceColumn("id", "String"),
            SourceColumn("tenant_id", "String"),
            SourceColumn("version", "UInt32"),
            SourceColumn("state", "String"),
        )
        val orderAdvSource = SourceState().apply {
            onSourcing(
                WowEnrichmentAdopted(
                    connection = "warehouse",
                    engine = "clickhouse",
                    database = DATABASE,
                    table = "shop__order_adv__state",
                    tableUuid = "u-adv",
                    tableEngine = "ReplacingMergeTree",
                    columns = advCols,
                    enrichment = WowEnrichment("shop-service", "shop", "order_adv", "state", "TENANT", "f", "w", "t", access = "default"),
                    tenantColumn = "tenant_id",
                    sensitivity = emptyList(),
                    declaredPaths = listOf("state.items", "state.items.sku", "state.items.qty"),
                    describedColumns = advCols,
                    tableReadMode = TableReadMode.FINAL,
                ),
            )
        }
        val paySource = analyst(
            "order_payments",
            listOf(
                SourceColumn("tenant", "String"),
                SourceColumn("order_id", "String"),
                SourceColumn("status", "String"),
                SourceColumn("paid", "Decimal(18, 2)"),
            ),
            tenant = "tenant",
        )
        return orderAdvId to (payId to mapOf(orderAdvId to orderAdvSource, payId to paySource))
    }

    private fun unnestRollupDefinition(orderAdvId: String, payId: String): DatasetDefinition = DatasetDefinition(
        sources = listOf(DatasetSource("o", orderAdvId)),
        subject = "o",
        unnests = listOf(DatasetUnnest("item", "o.state.items")),
        rollups = listOf(
            DatasetRollup(
                alias = "pay",
                sourceId = payId,
                groupBy = listOf(
                    DatasetRollupKey("tenant", "pay.tenant"),
                    DatasetRollupKey("order_id", "pay.order_id")
                ),
                metrics = listOf(
                    DatasetRollupMetric("paid_total", DatasetRollupFunction.SUM, "pay.paid"),
                    DatasetRollupMetric("paid_count", DatasetRollupFunction.COUNT),
                ),
                filters = listOf("pay.status = 'PAID'"),
            ),
        ),
        joins = listOf(
            DatasetJoin(
                alias = "pay",
                kind = DatasetJoinKind.LEFT,
                on = listOf(DatasetJoinKey("o.tenant_id", "pay.tenant"), DatasetJoinKey("o.id", "pay.order_id")),
            ),
        ),
        columns = listOf(
            DatasetColumn("order_id", from = "o.id"),
            DatasetColumn("sku", from = "item.sku"),
            DatasetColumn("qty", from = "item.qty"),
            DatasetColumn("paid_total", from = "pay.paid_total"),
            DatasetColumn("paid_count", from = "pay.paid_count"),
        ),
        identity = "order_id",
    )

    @Test
    fun `compiled unnest and rollup views execute cleanly on ClickHouse without fanout`() {
        val (orderAdvId, payAndSources) = prepareUnnestRollupSources()
        val (payId, sources) = payAndSources
        val compiled = DatasetCompiler.compile(
            unnestRollupDefinition(orderAdvId, payId),
            sources,
            "shop",
            "order_lines_rollup",
            1
        )
            as DatasetCompilation.Compiled
        execute(compiled.artifact.ddl)
        val rows = client.queryAll(
            "SELECT order_id, sku, qty, paid_total, paid_count FROM ${compiled.artifact.database}.${compiled.artifact.view} ORDER BY order_id, sku",
        )
        rows.assert().hasSize(3)
        rows[0].getString("order_id").assert().isEqualTo("o1")
        rows[0].getString("sku").assert().isEqualTo("SKU-A")
        rows[0].getString("paid_total").assert().isEqualTo("10.50")
        rows[0].getString("paid_count").assert().isEqualTo("2")
        rows[1].getString("order_id").assert().isEqualTo("o1")
        rows[1].getString("sku").assert().isEqualTo("SKU-B")
        rows[1].getString("paid_total").assert().isEqualTo("10.50")
        rows[2].getString("order_id").assert().isEqualTo("o2")
        rows[2].hasValue("paid_total").assert().isFalse()
    }

    /** Two `Decimal(76, 38)`, as a Wow table holds an exact decimal: ClickHouse's own 10.5 * 2 is -2.16 (#10400). */
    @Test
    fun `a view should compute with wide decimals, a source's or a rollup's, and keep their digits`() {
        val rows = pricesOf(
            "computed_prices",
            DatasetColumn("total", from = "sold.total"),
            DatasetColumn("product", expression = "p.price * p.rate"),
            DatasetColumn("quotient", expression = "sold.total / p.rate"),
            DatasetColumn("tenth", expression = "p.price = 0.1"),
            DatasetColumn("shown", expression = "toString(toDecimal64(p.rate, 2))"),
        )
        rows.map { it.getDouble("price") to it.getDouble("total") }.assert()
            .containsExactly(GREAT to GREAT, 10.5 to 10.5, 0.1 to 0.1)
        rows.take(2).map { it.getDouble("product") }.assert().containsExactly(GREAT * 4.35, 21.0)
        rows.take(2).map { it.getDouble("quotient") }.assert().containsExactly(GREAT / 4.35, 5.25)
        rows[2].hasValue("product").assert().isFalse()
        rows.map { it.getBoolean("tenth") }.assert().containsExactly(false, false, true)
        rows.map { it.getString("shown") }.assert().containsExactly("4.35", "2", null)
    }

    /** `ifNull(p.rate, 0)` is how a nullable amount is written: as a double, 0.1 and 0.2 add up to 0.30000000000000004. */
    @Test
    fun `a call that gives one of its wide decimals should keep its digits, and be computed with as its double`() {
        val rows = pricesOf(
            "chosen_prices",
            DatasetColumn("known", expression = "ifNull(p.rate, 0)"),
            DatasetColumn("greatest", expression = "greatest(p.price, if(p.id = 'p1', sold.total, 1), 0)"),
            DatasetColumn("text", expression = "toString(greatest(p.price, 0))"),
            DatasetColumn("tripled", expression = "ifNull(p.rate, 0) * 3"),
            DatasetColumn("label", expression = "concat(p.price, ' CNY')"),
        )
        val types = client.queryAll("DESCRIBE TABLE $DATABASE.chosen_prices")
            .associate { it.getString("name") to it.getString("type") }
        types["known"].assert().isEqualTo("Decimal(76, 38)")
        // The rollup is joined, so its total may be null.
        types["greatest"].assert().isEqualTo("Nullable(Decimal(76, 38))")
        rows.map { it.getDouble("greatest") }.assert().containsExactly(GREAT, 10.5, 1.0)
        rows.map { it.getString("text") }.assert().containsExactly("36893488147419103232", "10.5", "0.1")
        rows.map { it.getDouble("tripled") }.assert().containsExactly(4.35 * 3, 6.0, 0.0)
        rows.map { it.getString("label") }.assert()
            .containsExactly("36893488147419103232 CNY", "10.5 CNY", "0.1 CNY")
    }

    /** The rows of a view of three prices, the greatest first, over a rollup of them: the price, then [columns]. */
    private fun pricesOf(view: String, vararg columns: DatasetColumn): List<GenericRecord> {
        execute(
            "CREATE OR REPLACE TABLE $DATABASE.prices " +
                "(tenant String, id String, price Decimal(76, 38), rate Nullable(Decimal(76, 38))) " +
                "ENGINE = MergeTree ORDER BY (tenant, id)",
        )
        // A whole number past 64 bits, which ClickHouse's JSON functions read as 0, and a rate whose double is below 4.35.
        execute(
            "INSERT INTO $DATABASE.prices VALUES " +
                "('t1', 'p1', 10.5, 2), ('t1', 'p2', 0.1, NULL), ('t1', 'p3', '36893488147419103232', 4.35)",
        )
        val prices = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "prices")
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("p", prices)),
            subject = "p",
            rollups = listOf(
                DatasetRollup(
                    alias = "sold",
                    sourceId = prices,
                    groupBy = listOf(DatasetRollupKey("tenant", "sold.tenant"), DatasetRollupKey("id", "sold.id")),
                    metrics = listOf(DatasetRollupMetric("total", DatasetRollupFunction.SUM, "sold.price")),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "sold",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(DatasetJoinKey("p.tenant", "sold.tenant"), DatasetJoinKey("p.id", "sold.id")),
                ),
            ),
            columns = listOf(DatasetColumn("price", from = "p.price")) + columns,
        )
        val source = listOf(
            SourceColumn("tenant", "String"),
            SourceColumn("id", "String"),
            SourceColumn("price", "Decimal(76, 38)"),
            SourceColumn("rate", "Nullable(Decimal(76, 38))"),
        )
        val sources = mapOf(prices to analyst("prices", source, tenant = "tenant"))
        val compiled = DatasetCompiler.compile(definition, sources, "shop", "prices", 1) as DatasetCompilation.Compiled
        execute("CREATE OR REPLACE VIEW $DATABASE.$view AS ${compiled.artifact.select}")
        return client.queryAll("SELECT * FROM $DATABASE.$view ORDER BY price DESC")
    }

    private fun prepareNestedJoinKeySources(): Map<String, SourceState> {
        execute(
            "CREATE TABLE $DATABASE.erp__po__state (aggregate_id String, tenant_id String, version UInt32, state String) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, aggregate_id)",
        )
        execute(
            "CREATE TABLE $DATABASE.erp__supplier__state (aggregate_id String, tenant_id String, version UInt32, state String) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, aggregate_id)",
        )
        execute(
            "CREATE TABLE $DATABASE.erp__invoice__state (aggregate_id String, tenant_id String, version UInt32, state String) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, aggregate_id)",
        )
        execute(
            "INSERT INTO $DATABASE.erp__po__state VALUES " +
                "('po-1', 't1', 1, '{\"supplierBusinessPartner\":{\"id\":\"sup-old\",\"code\":\"OLD\"}}'), " +
                "('po-1', 't1', 2, '{\"supplierBusinessPartner\":{\"id\":\"sup-1\",\"code\":\"C1\"}}'), " +
                "('po-2', 't1', 1, '{\"supplierBusinessPartner\":{\"id\":\"sup-missing\",\"code\":\"NONE\"}}'), " +
                "('po-3', 't2', 1, '{\"supplierBusinessPartner\":{\"id\":\"sup-1\",\"code\":\"C1\"}}')",
        )
        execute(
            "INSERT INTO $DATABASE.erp__supplier__state VALUES " +
                "('sup-1', 't1', 1, '{\"name\":\"Acme Sensors\",\"profile\":{\"code\":\"C1\"}}'), " +
                "('sup-1', 't2', 1, '{\"name\":\"Other Tenant Supplier\",\"profile\":{\"code\":\"C1\"}}')",
        )
        execute(
            "INSERT INTO $DATABASE.erp__invoice__state VALUES " +
                "('inv-1', 't1', 1, '{\"purchaseOrder\":{\"id\":\"po-1\"},\"amount\":\"120.00\"}'), " +
                "('inv-2', 't2', 1, '{\"purchaseOrder\":{\"id\":\"po-1\"},\"amount\":\"999.00\"}')",
        )
        val poId = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "erp__po__state")
        val supId = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "erp__supplier__state")
        val invId = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "erp__invoice__state")
        return mapOf(
            poId to wowNestedSource(
                table = "erp__po__state",
                aggregate = "po",
                declaredPaths = listOf(
                    "state.supplierBusinessPartner",
                    "state.supplierBusinessPartner.id",
                    "state.supplierBusinessPartner.code",
                ),
            ),
            supId to wowNestedSource(
                table = "erp__supplier__state",
                aggregate = "supplier",
                declaredPaths = listOf("state.name", "state.profile", "state.profile.code"),
            ),
            invId to wowNestedSource(
                table = "erp__invoice__state",
                aggregate = "invoice",
                declaredPaths = listOf("state.purchaseOrder", "state.purchaseOrder.id", "state.amount"),
            ),
        )
    }

    private fun wowNestedSource(table: String, aggregate: String, declaredPaths: List<String>): SourceState =
        SourceState().apply {
            onSourcing(
                WowEnrichmentAdopted(
                    connection = "warehouse",
                    engine = "clickhouse",
                    database = DATABASE,
                    table = table,
                    tableUuid = "u-$aggregate",
                    tableEngine = "ReplacingMergeTree",
                    columns = listOf(
                        SourceColumn("aggregate_id", "String"),
                        SourceColumn("tenant_id", "String"),
                        SourceColumn("version", "UInt32"),
                        SourceColumn("state", "String"),
                    ),
                    enrichment = WowEnrichment("erp-service", "erp", aggregate, "state", "TENANT", "f", "w", "t", access = "default"),
                    tenantColumn = "tenant_id",
                    sensitivity = emptyList(),
                    declaredPaths = declaredPaths,
                    describedColumns = listOf(
                        SourceColumn("aggregate_id", "String"),
                        SourceColumn("tenant_id", "String"),
                        SourceColumn("version", "UInt32"),
                        SourceColumn("state", "String"),
                    ),
                    tableReadMode = TableReadMode.FINAL,
                ),
            )
        }

    private fun nestedJoinKeyDefinition(): DatasetDefinition {
        val poId = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "erp__po__state")
        val supId = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "erp__supplier__state")
        val invId = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "erp__invoice__state")
        return DatasetDefinition(
            sources = listOf(
                DatasetSource("po", poId),
                DatasetSource("sup", supId),
                DatasetSource("inv", invId),
            ),
            subject = "po",
            joins = listOf(
                DatasetJoin(
                    alias = "sup",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("po.tenant_id", "sup.tenant_id"),
                        DatasetJoinKey("po.state.supplierBusinessPartner.id", "sup.aggregate_id"),
                        DatasetJoinKey("po.state.supplierBusinessPartner.code", "sup.state.profile.code"),
                    ),
                ),
                DatasetJoin(
                    alias = "inv",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("po.tenant_id", "inv.tenant_id"),
                        DatasetJoinKey("po.aggregate_id", "inv.state.purchaseOrder.id"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("po_id", from = "po.aggregate_id"),
                DatasetColumn("supplier_id", from = "sup.aggregate_id"),
                DatasetColumn("supplier_name", from = "sup.state.name"),
                DatasetColumn("invoice_id", from = "inv.aggregate_id"),
                DatasetColumn("invoice_amount", from = "inv.state.amount"),
            ),
            identity = "po_id",
        )
    }

    @Test
    fun `compiled views with nested JSON sub-path join keys on left, right, and both sides execute on ClickHouse`() {
        val sources = prepareNestedJoinKeySources()
        val compiled = DatasetCompiler.compile(nestedJoinKeyDefinition(), sources, "erp", "po_supplier_invoice", 1)
            as DatasetCompilation.Compiled
        execute(compiled.artifact.ddl)
        val rows = client.queryAll(
            "SELECT tenant_id, po_id, supplier_id, supplier_name, invoice_id, invoice_amount " +
                "FROM ${compiled.artifact.database}.${compiled.artifact.view} ORDER BY tenant_id, po_id",
        )
        rows.assert().hasSize(3)
        // t1 / po-1: latest ReplacingMergeTree version matches t1 supplier and t1 invoice (never t2).
        rows[0].getString("tenant_id").assert().isEqualTo("t1")
        rows[0].getString("po_id").assert().isEqualTo("po-1")
        rows[0].getString("supplier_id").assert().isEqualTo("sup-1")
        rows[0].getString("supplier_name").assert().isEqualTo("Acme Sensors")
        rows[0].getString("invoice_id").assert().isEqualTo("inv-1")
        rows[0].getString("invoice_amount").assert().isEqualTo("120.00")
        // t1 / po-2: unmatched supplier and invoice stay NULL under join_use_nulls = 1.
        rows[1].getString("po_id").assert().isEqualTo("po-2")
        rows[1].hasValue("supplier_id").assert().isFalse()
        rows[1].hasValue("invoice_id").assert().isFalse()
        // t2 / po-3: tenant isolation pairs only t2's supplier and no t1 invoice.
        rows[2].getString("tenant_id").assert().isEqualTo("t2")
        rows[2].getString("po_id").assert().isEqualTo("po-3")
        rows[2].getString("supplier_name").assert().isEqualTo("Other Tenant Supplier")
        rows[2].hasValue("invoice_id").assert().isFalse()
    }

    private companion object {
        const val DATABASE = "wow_dataset_it"
        const val GREAT = 36893488147419103232.0
        val MEMBERS_ID = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "shop__member__state")
        val ORDERS_ID = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "orders")
        val REGIONS_ID = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "regions")

        val MEMBERS = SourceState().apply {
            onSourcing(
                WowEnrichmentAdopted(
                    connection = "warehouse",
                    engine = "clickhouse",
                    database = DATABASE,
                    table = "shop__member__state",
                    tableUuid = "u",
                    tableEngine = "ReplacingMergeTree",
                    columns = listOf(
                        SourceColumn("id", "String"),
                        SourceColumn("tenant_id", "String"),
                        SourceColumn("owner_id", "String"),
                        SourceColumn("version", "UInt32"),
                        SourceColumn("state", "String"),
                    ),
                    enrichment = WowEnrichment(
                        "shop-service",
                        "shop",
                        "member",
                        "state",
                        "TENANT",
                        "f",
                        "w",
                        "t",
                        access = "default",
                    ),
                    tenantColumn = "tenant_id",
                    ownerColumn = "owner_id",
                    sensitivity = listOf(
                        FieldSensitivity("state.customer.phone", SensitivityLevel.DISPLAY, keepPrefix = 3),
                        FieldSensitivity("state", SensitivityLevel.DISPLAY),
                    ),
                    declaredPaths = listOf(
                        "state.customer",
                        "state.customer.name",
                        "state.customer.phone",
                    ),
                    describedColumns = listOf(
                        SourceColumn("id", "String"),
                        SourceColumn("tenant_id", "String"),
                        SourceColumn("owner_id", "String"),
                        SourceColumn("version", "UInt32"),
                        SourceColumn("state", "String"),
                    ),
                    tableReadMode = TableReadMode.FINAL,
                ),
            )
        }
        val ORDERS = analyst(
            "orders",
            listOf("tenant", "id", "member_id", "region").map { SourceColumn(it, "String") } +
                SourceColumn("amount", "Decimal(18, 2)") + SourceColumn("placed_at", "DateTime64(3, 'UTC')"),
            tenant = "tenant",
        )
        val REGIONS = analyst("regions", listOf(SourceColumn("code", "String"), SourceColumn("name", "String")))
        val SOURCES = mapOf(MEMBERS_ID to MEMBERS, ORDERS_ID to ORDERS, REGIONS_ID to REGIONS)

        val DEFINITION = DatasetDefinition(
            sources = listOf(
                DatasetSource("o", ORDERS_ID),
                DatasetSource("m", MEMBERS_ID),
                DatasetSource("r", REGIONS_ID)
            ),
            subject = "o",
            joins = listOf(
                DatasetJoin(
                    "m",
                    listOf(DatasetJoinKey("o.tenant", "m.tenant_id"), DatasetJoinKey("o.member_id", "m.id")),
                    DatasetJoinKind.LEFT,
                ),
                DatasetJoin("r", listOf(DatasetJoinKey("o.region", "r.code"))),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.id"),
                DatasetColumn("member_name", expression = "nullIf(m.state.customer.name, '')"),
                DatasetColumn("member_phone", from = "m.state.customer.phone"),
                DatasetColumn("region", from = "r.name"),
                DatasetColumn("month", expression = "toStartOfMonth(o.placed_at)"),
                DatasetColumn("big", expression = "o.amount >= 10 and o.region in ('n', 'e')"),
            ),
            filters = listOf(
                "o.amount > 0",
                "o.region != 'x' and containsIgnoreCase(r.name, 'O') and o.amount between 0.01 and 1000",
                "startsWithIgnoreCase(o.id, 'O') and m.state.customer.name not in ('Old')",
            ),
            identity = "order_id",
        )

        fun analyst(table: String, columns: List<SourceColumn>, tenant: String? = null): SourceState = SourceState().apply {
            onSourcing(
                SourceDrafted(
                    "warehouse",
                    "clickhouse",
                    DATABASE,
                    table,
                    "u",
                    "MergeTree",
                    columns,
                    TableReadMode.DIRECT
                ),
            )
            onSourcing(SourceRevised(tenant, tenantless = tenant == null))
            onSourcing(SourceSensitivityReviewed(columns.map { FieldSensitivity(it.name) }))
            onSourcing(SourceReviewed)
        }
    }
}
