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

package me.ahoo.wow.test.query

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.query.dsl.aggregationQuery
import me.ahoo.wow.api.query.dsl.countQuery
import me.ahoo.wow.api.query.dsl.cursorQuery
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.query.dsl.pagedQuery
import me.ahoo.wow.api.query.dsl.singleQuery
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.DatasetQueries
import me.ahoo.wow.api.read.aggregate
import me.ahoo.wow.api.read.datasets
import me.ahoo.wow.api.read.dynamic
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetSource
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.test.query.InventoryModels.Companion.SHELF
import me.ahoo.wow.test.query.InventoryModels.Companion.STOCK
import me.ahoo.wow.test.query.InventoryModels.Shelf
import me.ahoo.wow.test.reactorSpec
import me.ahoo.wow.test.sagaSpec
import me.ahoo.wow.test.stateEvent
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

/**
 * In-memory dataset testing on [MemoryQueries]: covers CRUD-like query shapes (`single`, `list`, `stream`, `paged`,
 * `cursor`, `count`, `aggregate`), caller scopes (`tenant`, `tenantless`, `owner`, `space`, bound aggregate `access`),
 * sensitivity masking and source lineage, unavailable dataset refusals, and processor spec integration.
 */
class MemoryQueriesDatasetTest {
    data class SaleRow(
        val id: String,
        val tenantId: String,
        val region: String,
        val amount: Long,
        val eventTime: Long,
        val ownerId: String? = null,
        val spaceId: String? = null,
        val customerPhone: String? = null,
        val secretNote: String? = null,
    )

    data class RegionTotal(val region: String, val totalAmount: Double, val rowCount: Long)

    private fun MemoryQueries.seedSales(
        rows: List<SaleRow> = defaultSales(),
        sourceProtections: Map<String, QueryDatasetSource.Column> = emptyMap(),
    ): MemoryQueries = dataset(
        SALES,
        rows = rows,
        sourceProtections = sourceProtections,
    ) {
        tenant("tenantId")
        owner("ownerId")
        space("spaceId")
        identity("id")
        eventTime("eventTime")
        title("Sales")
        field("id") { types(QueryValueType.STRING) }
        field("tenantId") { types(QueryValueType.STRING) }
        field("ownerId") {
            types(QueryValueType.STRING)
            nullable(true)
        }
        field("spaceId") {
            types(QueryValueType.STRING)
            nullable(true)
        }
        field("region") { types(QueryValueType.STRING) }
        field("amount") { types(QueryValueType.INTEGER) }
        field("eventTime") { types(QueryValueType.INTEGER) }
        field("customerPhone") {
            types(QueryValueType.STRING)
            nullable(true)
        }
        field("secretNote") {
            types(QueryValueType.STRING)
            nullable(true)
        }
        sensitive("customerPhone", SensitivityLevel.DISPLAY, QueryMask.Keep.of(suffix = 4))
        sensitive("secretNote", SensitivityLevel.CONFIDENTIAL, QueryMask.FULL)
    }

    private fun defaultSales(): List<SaleRow> = listOf(
        SaleRow("s-1", "acme", "east", 100L, 1_000L, "alice", "sp-a", "13800138000", "top-secret-1"),
        SaleRow("s-2", "acme", "east", 250L, 2_000L, "alice", "sp-a", "13900139000", "top-secret-2"),
        SaleRow("s-3", "acme", "west", 400L, 3_000L, "bob", "sp-b", "13700137000", "top-secret-3"),
        SaleRow("s-4", "other", "east", 999L, 4_000L, "carol", "sp-c", "13600136000", "top-secret-4"),
    )

    /** A caller of [tenant] with no owner, whose resolver states that they reach the whole tenant. */
    private fun staffOf(tenant: String): Caller = Caller.of(tenantId = tenant, tenantLevel = true)

    @Test
    fun `datasets should hold a caller with no owner to the rows that record none`(): Unit = runBlocking {
        val queries = memoryQueries {
            seedSales(rows = defaultSales() + SaleRow("s-5", "acme", "west", 50L, 5_000L))
        }
        val guest = Caller.of(tenantId = "acme", subject = "guest")
        queries.of(guest).datasets<SaleRow>(SALES).list(listQuery { }).toList()
            .map { it.id }.assert().containsExactly("s-5")
        queries.of(staffOf("acme")).datasets<SaleRow>(SALES).list(listQuery { }).toList()
            .map { it.id }.assert().containsExactlyInAnyOrder("s-1", "s-2", "s-3", "s-5")
    }

    @Test
    fun `datasets should expose DatasetQueries with name and dynamic re-decoding`(): Unit = runBlocking {
        val queries = memoryQueries { seedSales() }
        val acme = queries.of(staffOf("acme"))
        val typed: DatasetQueries<SaleRow> = acme.datasets(SALES)
        typed.name.assert().isEqualTo(SALES)
        val dynamic: DatasetQueries<ObjectNode> = typed.dynamic()
        dynamic.name.assert().isEqualTo(SALES)
        dynamic.single(singleQuery { filter { "id" eq "s-2" } })!!["amount"].asLong().assert().isEqualTo(250L)
    }

    @Test
    fun `datasets should support single, list, stream, paged, cursor, count, and aggregate in memory`(): Unit =
        runBlocking {
            val queries = memoryQueries { seedSales() }
            val acme = queries.of(staffOf("acme"))

            // Typed and dynamic ObjectNode overloads via DatasetName.
            acme.datasets<SaleRow>(SALES).single(singleQuery { filter { "id" eq "s-2" } })!!.amount
                .assert().isEqualTo(250L)
            acme.datasets<SaleRow>(SALES).list(listQuery { sort { "amount".asc() } }).toList()
                .map { it.id }.assert().containsExactly("s-1", "s-2", "s-3")
            acme.datasets<ObjectNode>(SALES).list(listQuery { filter { "region" eq "west" } }).toList()
                .single()["id"].asString().assert().isEqualTo("s-3")
            acme.datasets<ObjectNode>(SALES).count(countQuery { filter { "region" eq "east" } }).count
                .assert().isEqualTo(2L)

            // Paged, cursor, and stream.
            val page = acme.datasets<SaleRow>(SALES).paged(
                pagedQuery {
                    sort { "amount".asc() }
                    pagination {
                        index(1)
                        size(2)
                    }
                }
            )
            page.total.assert().isEqualTo(3L)
            page.list.map { it.id }.assert().containsExactly("s-1", "s-2")

            val firstCursor = acme.datasets<SaleRow>(SALES).cursor(
                cursorQuery {
                    sort { "amount".asc() }
                    size(2)
                }
            )
            firstCursor.list.map { it.id }.assert().containsExactly("s-1", "s-2")
            firstCursor.nextCursor.assert().isNotNull()
            val secondCursor = acme.datasets<SaleRow>(SALES).cursor(
                cursorQuery {
                    sort { "amount".asc() }
                    size(2)
                    cursor(firstCursor.nextCursor!!)
                },
            )
            secondCursor.list.map { it.id }.assert().containsExactly("s-3")
            secondCursor.nextCursor.assert().isNull()

            val streamed = acme.datasets<SaleRow>(SALES).stream(listQuery { sort { "amount".asc() } }).toList()
            streamed.map { it.row.id }.assert().containsExactly("s-1", "s-2", "s-3")

            // Aggregation.
            val totals = acme.datasets<SaleRow>(SALES).aggregate<RegionTotal>(
                aggregationQuery {
                    terms("region", alias = "region")
                    sum("amount", alias = "totalAmount")
                    count(alias = "rowCount")
                },
            ).toList().associateBy { it.region }
            totals["east"]!!.assert().isEqualTo(RegionTotal("east", 350.0, 2L))
            totals["west"]!!.assert().isEqualTo(RegionTotal("west", 400.0, 1L))
        }

    @Test
    fun `datasets should enforce tenant, owner, space, and tenantless caller scopes`(): Unit = runBlocking {
        val queries = memoryQueries {
            seedSales()
            dataset("shop", "global_catalog", rows = listOf(mapOf("id" to "g-1", "label" to "Promo"))) {
                tenantless()
                identity("id")
                field("id") { types(QueryValueType.STRING) }
                field("label") { types(QueryValueType.STRING) }
            }
        }

        // Owner + space isolation.
        val alice = queries.of(Caller.of(tenantId = "acme", scope = Scope("alice", "sp-a"), subject = "alice"))
        alice.datasets<SaleRow>(SALES).list(listQuery { }).toList().map { it.id }
            .assert().containsExactlyInAnyOrder("s-1", "s-2")

        val aliceWrongSpace = queries.of(
            Caller.of(tenantId = "acme", scope = Scope("alice", "sp-b"), subject = "alice")
        )
        aliceWrongSpace.datasets<SaleRow>(SALES).list(listQuery { }).toList().assert().isEmpty()

        // Cross-tenant isolation vs trusted read.
        queries.of(staffOf("other")).datasets<SaleRow>(SALES).list(listQuery { }).toList()
            .map { it.id }.assert().containsExactly("s-4")
        queries.trusted().datasets<SaleRow>(SALES).count(countQuery { }).count.assert().isEqualTo(4L)

        // Tenantless dataset visible to default tenant and trusted, hidden from non-default tenants.
        val defaultCaller = staffOf(Caller.DEFAULT_TENANT)
        queries.of(defaultCaller).datasets<ObjectNode>(GLOBAL_CATALOG).list(listQuery { }).toList()
            .single()["id"].asString().assert().isEqualTo("g-1")
        assertThrows<IllegalArgumentException> {
            queries.of(staffOf("acme")).datasets<ObjectNode>(GLOBAL_CATALOG)
        }
    }

    @Test
    fun `datasets should enforce sensitivity masking and source lineage protections`(): Unit = runBlocking {
        val lineageDataset = QueryDataset.of(DatasetName.of("shop", "lineage_sales")) {
            tenant("tenantId")
            identity("id")
            field("id") { types(QueryValueType.STRING) }
            field("tenantId") { types(QueryValueType.STRING) }
            field("email") { types(QueryValueType.STRING) }
        }
        val queries = memoryQueries {
            seedSales()
            dataset(
                lineageDataset,
                rows = listOf(mapOf("id" to "l-1", "tenantId" to "acme", "email" to "alice@example.com")),
                sourceProtections = mapOf(
                    "email" to QueryDatasetSource.Masked.of("state.email", SensitivityLevel.DISPLAY, QueryMask.FULL),
                ),
            )
        }

        // Declared DISPLAY masked for caller, revealed for trusted().revealed(); CONFIDENTIAL stays masked.
        val masked = queries.of(staffOf("acme")).datasets<SaleRow>(SALES)
            .single(singleQuery { filter { "id" eq "s-1" } })!!
        masked.customerPhone.assert().isEqualTo("*******8000")
        masked.secretNote.assert().isEqualTo("************")

        val revealed = queries.trusted().revealed().datasets<SaleRow>(SALES)
            .single(singleQuery { filter { "id" eq "s-1" } })!!
        revealed.customerPhone.assert().isEqualTo("13800138000")
        revealed.secretNote.assert().isEqualTo("************")

        // Source lineage protects email even though the dataset declaration omitted sensitive("email", ...).
        val lineageRow = queries.of(staffOf("acme"))
            .datasets<ObjectNode>(LINEAGE_SALES)
            .single(singleQuery { filter { "id" eq "l-1" } })!!
        lineageRow["email"].asString().assert().isEqualTo("*****************")
        queries.trusted().revealed().datasets<ObjectNode>(LINEAGE_SALES)
            .single(singleQuery { filter { "id" eq "l-1" } })!!["email"].asString()
            .assert().isEqualTo("alice@example.com")
    }

    @Test
    fun `datasets bound to an aggregate should inherit snapshot access records under AccessPolicy`(): Unit =
        runBlocking {
            val zone = AccessAttribute.single<Shelf, String>("zone", String::class.java)
            val zonePolicy = accessPolicy<Shelf> {
                read { caller -> zone eq (caller.attributes["zone"]?.firstOrNull() ?: "") }
                write { denyAll() }
            }
            val queries = memoryQueries(access = listOf(zonePolicy)) {
                snapshot(SHELF, "sh-1", Shelf("north"), tenantId = "acme", access = mapOf("zone" to "north"))
                snapshot(SHELF, "sh-2", Shelf("south"), tenantId = "acme", access = mapOf("zone" to "south"))
                dataset(
                    "inventory",
                    "shelf_metrics",
                    rows = listOf(
                        mapOf("id" to "m-1", "tenantId" to "acme", "shelfId" to "sh-1", "units" to 10),
                        mapOf("id" to "m-2", "tenantId" to "acme", "shelfId" to "sh-2", "units" to 20),
                    )
                ) {
                    tenant("tenantId")
                    access("inventory.shelf", "shelfId")
                    identity("id")
                    field("id") { types(QueryValueType.STRING) }
                    field("tenantId") { types(QueryValueType.STRING) }
                    field("shelfId") { types(QueryValueType.STRING) }
                    field("units") { types(QueryValueType.INTEGER) }
                }
            }

            val northCaller = Caller.of(tenantId = "acme", attributes = mapOf("zone" to listOf("north")))
            val southCaller = Caller.of(tenantId = "acme", attributes = mapOf("zone" to listOf("south")))
            queries.of(northCaller).datasets<ObjectNode>(SHELF_METRICS).list(listQuery { }).toList()
                .map { it["id"].asString() }.assert().containsExactly("m-1")
            queries.of(southCaller).datasets<ObjectNode>(SHELF_METRICS).list(listQuery { }).toList()
                .map { it["id"].asString() }.assert().containsExactly("m-2")

            // Advancing snapshot version updates which rows northCaller sees; empty access hides it again.
            queries.snapshot(
                SHELF,
                "sh-2",
                Shelf("north"),
                tenantId = "acme",
                version = 2,
                access = mapOf("zone" to "north"),
            )
            queries.of(northCaller).datasets<ObjectNode>(SHELF_METRICS).list(listQuery { }).toList()
                .map { it["id"].asString() }.assert().containsExactlyInAnyOrder("m-1", "m-2")
            queries.snapshot(SHELF, "sh-2", Shelf("north"), tenantId = "acme", version = 3, access = emptyMap())
            queries.of(northCaller).datasets<ObjectNode>(SHELF_METRICS).list(listQuery { }).toList()
                .map { it["id"].asString() }.assert().containsExactly("m-1")
        }

    @Test
    fun `datasets should deep-copy ObjectNode rows and preserve unavailable refusals`(): Unit = runBlocking {
        val objectRow = WowJson.mapper.valueToTree<ObjectNode>(
            SaleRow("s-10", "acme", "south", 600L, 10_000L, "alice", "sp-a"),
        )
        val offline = QueryDataset.of(DatasetName.of("shop", "offline_start")) {
            tenant("tenantId")
            identity("id")
            field("id") { types(QueryValueType.STRING) }
            field("tenantId") { types(QueryValueType.STRING) }
        }.withUnavailable("backfilling")

        val queries = memoryQueries {
            dataset(SALES, rows = listOf(objectRow)) {
                tenant("tenantId")
                identity("id")
                field("id") { types(QueryValueType.STRING) }
                field("tenantId") { types(QueryValueType.STRING) }
                field("region") { types(QueryValueType.STRING) }
                field("amount") { types(QueryValueType.INTEGER) }
                field("eventTime") { types(QueryValueType.INTEGER) }
            }
            dataset(offline)
        }
        objectRow.put("region", "mutated")

        val acme = staffOf("acme")
        queries.of(acme).datasets<SaleRow>(SALES).list(listQuery { }).toList().single().region
            .assert().isEqualTo("south")
        assertThrows<WowProblemException> {
            queries.of(acme).datasets<ObjectNode>(DatasetName.of("shop", "offline_start")).list(listQuery { }).toList()
        }.let { problem ->
            problem.code.assert().isEqualTo(FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
            problem.status.assert().isEqualTo(409)
            problem.message.assert().contains("backfilling")
        }
    }

    @Test
    fun `datasets should support empty defaults and non-string storage table fallback`(): Unit = runBlocking {
        val queries = memoryQueries()
        val acme = staffOf("acme")
        val emptyDeclared = QueryDataset.of(DatasetName.of("shop", "empty_one")) {
            tenant("tenantId")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", 42))
            field("id") { types(QueryValueType.STRING) }
            field("tenantId") { types(QueryValueType.STRING) }
        }
        queries.dataset(emptyDeclared)
        queries.dataset(DatasetName.of("shop", "empty_two")) {
            tenant("tenantId")
            identity("id")
            field("id") { types(QueryValueType.STRING) }
            field("tenantId") { types(QueryValueType.STRING) }
        }
        queries.of(acme).datasets<ObjectNode>(DatasetName.of("shop", "empty_one")).count(countQuery { }).count
            .assert().isEqualTo(0L)
        queries.of(acme).datasets<ObjectNode>(DatasetName.of("shop", "empty_two")).count(countQuery { }).count
            .assert().isEqualTo(0L)
    }

    @Test
    fun `processor specs should query in-memory datasets pinned to the commit tenant`() {
        class OrderPlaced(val region: String)
        data class AlertHighVolume(val region: String, val total: Long)

        val saga = ProcessorBinding.saga(
            "SalesAlertSaga",
            "onOrderPlaced",
            OrderPlaced::class.java,
            derives = listOf(AlertHighVolume::class.java),
        ) { event: StateEvent<OrderPlaced>, context ->
            val total = context.queries.datasets<SaleRow>(SALES)
                .list(listQuery { filter { "region" eq event.state.region } })
                .toList()
                .sumOf { it.amount }
            listOf(
                CommandRequest.to(
                    STOCK.ref(context.queries.tenantId, event.state.region),
                    AlertHighVolume(event.state.region, total)
                )
            )
        }
        val event = stateEvent(
            AggregateType("shop", "order").ref("acme", "o-1"),
            OrderPlaced("east"),
            AlertHighVolume("east", 0L)
        )

        sagaSpec(listOf(saga)) {
            givenQueries(memoryQueries { seedSales() })
            whenEvent(event) {
                expectCommand(AlertHighVolume("east", 350L), to = STOCK.ref("acme", "east"))
            }
        }

        val observedCounts = mutableListOf<Long>()
        val reactor = ProcessorBinding.react("SalesWatcher", "onOrderPlaced", OrderPlaced::class.java) { _, context ->
            observedCounts += context.queries.datasets<ObjectNode>(SALES).count(countQuery { }).count
        }
        val explicitDataset = QueryDataset.of(DatasetName.of("shop", "sales")) {
            tenant("tenantId")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "custom_sales_table"))
            field("id") { types(QueryValueType.STRING) }
            field("tenantId") { types(QueryValueType.STRING) }
            field("region") { types(QueryValueType.STRING) }
            field("amount") { types(QueryValueType.INTEGER) }
            field("eventTime") { types(QueryValueType.INTEGER) }
        }
        reactorSpec(listOf(reactor)) {
            givenQueries(memoryQueries { dataset(explicitDataset, defaultSales()) })
            whenEvent(event) { expectNoError() }
        }
        observedCounts.assert().containsExactly(3L)
    }

    @Test
    fun `unregistered datasets and non-object rows should be rejected clearly`(): Unit = runBlocking {
        val queries = memoryQueries()
        val missing = DatasetName.of("shop", "missing")
        assertThrows<IllegalArgumentException> {
            queries.of(staffOf("acme")).datasets<ObjectNode>(missing)
        }
        assertThrows<IllegalArgumentException> {
            queries.dataset(SALES, rows = listOf("not-an-object")) {
                tenant("tenantId")
                field("tenantId") { types(QueryValueType.STRING) }
            }
        }.message.assert().contains("JSON object")
    }

    @Test
    fun `binding a dataset without explicit table storage preserves all metadata fields`(): Unit = runBlocking {
        val metric = me.ahoo.wow.query.descriptor.SemanticMetricDescriptor.of(
            name = "total_amount",
            metric = me.ahoo.wow.api.query.AggregationMetric.Numeric(
                me.ahoo.wow.api.query.AggregationFunction.SUM,
                me.ahoo.wow.api.query.AggregationExpression.Field(me.ahoo.wow.api.query.QueryField("amount")),
                "total_amount",
            ),
            title = "Total Amount",
        )
        val original = QueryDataset.of(DatasetName.of("shop", "rich_sales")) {
            tenant("tenantId")
            identity("id")
            title("Rich Sales")
            description("Sales with full metadata")
            tags("finance", "daily")
            metric(metric)
            fieldGroup("amount", "measures")
            exactNumber("amount", true)
            field("id") { types(QueryValueType.STRING) }
            field("tenantId") { types(QueryValueType.STRING) }
            field("amount") { types(QueryValueType.DECIMAL) }
        }
        val queries = memoryQueries { dataset(original, emptyList()) }
        val datasetsField = MemoryQueries::class.java.getDeclaredField("datasets").apply { isAccessible = true }
        val datasets = datasetsField.get(queries) as me.ahoo.wow.query.dataset.QueryDatasets
        val bound = datasets[original.name]!!
        bound.description.assert().isEqualTo("Sales with full metadata")
        bound.tags.assert().containsExactly("finance", "daily")
        bound.metrics.assert().containsExactly(metric)
        bound.fieldGroups.assert().isEqualTo(original.fieldGroups)
        bound.exactNumbers.assert().isEqualTo(original.exactNumbers)
    }

    private companion object {
        val SALES: DatasetName = DatasetName.of("shop", "sales")
        val GLOBAL_CATALOG: DatasetName = DatasetName.of("shop", "global_catalog")
        val LINEAGE_SALES: DatasetName = DatasetName.of("shop", "lineage_sales")
        val SHELF_METRICS: DatasetName = DatasetName.of("inventory", "shelf_metrics")
    }
}
