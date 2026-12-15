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
import me.ahoo.wow.api.annotation.ExperimentalWowApi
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
 * `cursor`, `count`, `aggregate`, `describeDataset`), caller scopes (`tenant`, `tenantless`, `owner`, `space`, bound
 * aggregate `access`), sensitivity masking and source lineage, provisional and unavailable lifecycle transitions, and
 * processor spec integration.
 */
@OptIn(ExperimentalWowApi::class)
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
        provisional: Boolean = false,
        unavailable: String? = null,
        sourceProtections: Map<String, QueryDatasetSource.Column> = emptyMap(),
    ): MemoryQueries = dataset(
        SALES,
        rows = rows,
        sourceProtections = sourceProtections,
        provisional = provisional,
        unavailable = unavailable,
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

    @Test
    fun `datasets should expose DatasetQueries with name and dynamic re-decoding`(): Unit = runBlocking {
        val queries = memoryQueries { seedSales() }
        val acme = queries.of(Caller.of(tenantId = "acme"))
        val typed: DatasetQueries<SaleRow> = acme.datasets(SALES)
        typed.name.assert().isEqualTo(SALES)
        val dynamic: DatasetQueries<ObjectNode> = typed.dynamic()
        dynamic.name.assert().isEqualTo(SALES)
        dynamic.single(singleQuery { filter { "id" eq "s-2" } })!!["amount"].asLong().assert().isEqualTo(250L)
        val byContextAndName: DatasetQueries<ObjectNode> = acme.datasets("shop", "sales")
        byContextAndName.name.assert().isEqualTo(SALES)
    }

    @Test
    fun `datasets should support single, list, stream, paged, cursor, count, aggregate, and describe in memory`(): Unit =
        runBlocking {
            val queries = memoryQueries { seedSales() }
            val acme = queries.of(Caller.of(tenantId = "acme"))

            // Typed via DatasetName and (context, name), plus dynamic ObjectNode overloads.
            acme.datasets<SaleRow>(SALES).single(singleQuery { filter { "id" eq "s-2" } })!!.amount
                .assert().isEqualTo(250L)
            acme.datasets<SaleRow>("shop", "sales").list(listQuery { sort { "amount".asc() } }).toList()
                .map { it.id }.assert().containsExactly("s-1", "s-2", "s-3")
            acme.datasets("shop", "sales").list(listQuery { filter { "region" eq "west" } }).toList()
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

            // Describe returns the real QueryModelDescriptor wire JSON (both caller-scoped and trusted defaults).
            val descriptor = queries.describeDataset("shop", "sales", Caller.of(tenantId = "acme"))
            descriptor["model"].asString().assert().isEqualTo("dataset")
            descriptor["version"].asString().assert().isNotEmpty()
            descriptor["fields"].values().map { it["path"].asString() }.assert().contains("region", "amount")
            queries.describeDataset(SALES)["model"].asString().assert().isEqualTo("dataset")
            queries.describeDataset("shop", "sales")["model"].asString().assert().isEqualTo("dataset")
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
        queries.of(Caller.of(tenantId = "other")).datasets<SaleRow>(SALES).list(listQuery { }).toList()
            .map { it.id }.assert().containsExactly("s-4")
        queries.trusted().datasets<SaleRow>(SALES).count(countQuery { }).count.assert().isEqualTo(4L)

        // Tenantless dataset visible to default tenant and trusted, hidden from non-default tenants.
        val defaultCaller = Caller.of(tenantId = Caller.DEFAULT_TENANT)
        queries.of(defaultCaller).datasets("shop", "global_catalog").list(listQuery { }).toList()
            .single()["id"].asString().assert().isEqualTo("g-1")
        assertThrows<IllegalArgumentException> {
            queries.of(Caller.of(tenantId = "acme")).datasets("shop", "global_catalog")
        }
        assertThrows<IllegalArgumentException> {
            queries.describeDataset("shop", "global_catalog", Caller.of(tenantId = "acme"))
        }
        assertThrows<WowProblemException> {
            queries.describeDataset(SALES, Caller.of(tenantId = "acme", subject = "service:spoof"))
        }.status.assert().isEqualTo(403)
    }

    @Test
    fun `datasets should enforce sensitivity masking and source lineage protections`(): Unit = runBlocking {
        val lineageDataset = QueryDataset.of(AggregateType("shop", "lineage_sales")) {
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
        val masked = queries.of(Caller.of(tenantId = "acme")).datasets<SaleRow>(SALES)
            .single(singleQuery { filter { "id" eq "s-1" } })!!
        masked.customerPhone.assert().isEqualTo("*******8000")
        masked.secretNote.assert().isEqualTo("************")

        val revealed = queries.trusted().revealed().datasets<SaleRow>(SALES)
            .single(singleQuery { filter { "id" eq "s-1" } })!!
        revealed.customerPhone.assert().isEqualTo("13800138000")
        revealed.secretNote.assert().isEqualTo("************")

        // Source lineage protects email even though the dataset declaration omitted sensitive("email", ...).
        val lineageRow = queries.of(Caller.of(tenantId = "acme"))
            .datasets("shop", "lineage_sales")
            .single(singleQuery { filter { "id" eq "l-1" } })!!
        lineageRow["email"].asString().assert().isEqualTo("*****************")
        queries.trusted().revealed().datasets("shop", "lineage_sales")
            .single(singleQuery { filter { "id" eq "l-1" } })!!["email"].asString()
            .assert().isEqualTo("alice@example.com")
    }

    @Test
    fun `datasets bound to an aggregate should inherit snapshot and datasetAccess records under AccessPolicy`(): Unit =
        runBlocking {
            val zone = AccessAttribute.single<Shelf, String>("zone", String::class.java)
            val zonePolicy = accessPolicy<Shelf> {
                read { caller -> zone eq (caller.attributes["zone"]?.firstOrNull() ?: "") }
                write { denyAll() }
            }
            val queries = memoryQueries(access = listOf(zonePolicy)) {
                snapshot(SHELF, "sh-1", Shelf("north"), tenantId = "acme", access = mapOf("zone" to "north"))
                datasetAccess(SHELF, "sh-2", mapOf("zone" to "south"), tenantId = "acme")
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
            queries.of(northCaller).datasets("inventory", "shelf_metrics").list(listQuery { }).toList()
                .map { it["id"].asString() }.assert().containsExactly("m-1")
            queries.of(southCaller).datasets("inventory", "shelf_metrics").list(listQuery { }).toList()
                .map { it["id"].asString() }.assert().containsExactly("m-2")

            // Advancing aggregate access version immediately changes which rows northCaller sees; null clears it.
            queries.datasetAccess(SHELF, "sh-2", mapOf("zone" to "north"), tenantId = "acme", version = 2)
            queries.of(northCaller).datasets("inventory", "shelf_metrics").list(listQuery { }).toList()
                .map { it["id"].asString() }.assert().containsExactlyInAnyOrder("m-1", "m-2")
            queries.datasetAccess(SHELF, "sh-2", null, tenantId = "acme", version = 3)
            queries.of(northCaller).datasets("inventory", "shelf_metrics").list(listQuery { }).toList()
                .map { it["id"].asString() }.assert().containsExactly("m-1")

            // Default tenantId / owner / version overload works for default-tenant datasets.
            queries.datasetAccess(SHELF, "sh-default", mapOf("zone" to "north"))
            queries.datasetRows(
                "inventory",
                "shelf_metrics",
                mapOf("id" to "m-d", "tenantId" to Caller.DEFAULT_TENANT, "shelfId" to "sh-default", "units" to 5),
            )
            val defaultNorth = Caller.of(
                tenantId = Caller.DEFAULT_TENANT,
                attributes = mapOf("zone" to listOf("north")),
            )
            queries.of(defaultNorth).datasets("inventory", "shelf_metrics").list(listQuery { }).toList()
                .map { it["id"].asString() }.assert().containsExactly("m-d")
        }

    @Test
    fun `datasets should support provisional and unavailable lifecycle transitions`(): Unit = runBlocking {
        val queries = memoryQueries { seedSales(provisional = true) }
        val acme = Caller.of(tenantId = "acme")

        // Provisional cold-start: compiled schema is provisional, describe succeeds, and queries return empty results.
        queries.isDatasetProvisional(SALES).assert().isTrue()
        queries.describeDataset(SALES, acme)["model"].asString().assert().isEqualTo("dataset")
        queries.of(acme).datasets<SaleRow>(SALES).list(listQuery { }).toList().assert().isEmpty()
        queries.of(acme).datasets<SaleRow>(SALES).count(countQuery { }).count.assert().isEqualTo(0L)
        queries.of(acme).datasets<SaleRow>(SALES).paged(
            pagedQuery {
                pagination {
                    index(1)
                    size(10)
                }
            }
        ).list
            .assert().isEmpty()
        queries.of(acme).datasets<SaleRow>(SALES).cursor(cursorQuery { size(10) }).list.assert().isEmpty()
        queries.of(acme).datasets<SaleRow>(SALES).single(singleQuery { }).assert().isNull()
        queries.of(acme).datasets<SaleRow>(SALES).aggregate<RegionTotal>(
            aggregationQuery {
                terms("region", alias = "region")
                sum("amount", alias = "totalAmount")
                count(alias = "rowCount")
            },
        ).toList().assert().isEmpty()

        // Materialized: provisional=false flips compiled schema provisional flag and serves seeded & updated rows.
        queries.datasetProvisional(SALES, false)
        queries.isDatasetProvisional(SALES).assert().isFalse()
        queries.of(acme).datasets<SaleRow>(SALES).count(countQuery { }).count.assert().isEqualTo(3L)

        queries.datasetRows(SALES, SaleRow("s-9", "acme", "north", 500L, 9_000L, "alice", "sp-a"))
        queries.of(acme).datasets<SaleRow>(SALES).list(listQuery { }).toList().map { it.id }
            .assert().containsExactly("s-9")

        // Replacing rows by (context, name) with a mutable ObjectNode isolates mutations via deep copy.
        val objectRow = WowJson.mapper.valueToTree<ObjectNode>(
            SaleRow("s-10", "acme", "south", 600L, 10_000L, "alice", "sp-a"),
        )
        queries.datasetRows("shop", "sales", objectRow)
        objectRow.put("region", "mutated")
        queries.of(acme).datasets<SaleRow>(SALES).list(listQuery { }).toList().single().region
            .assert().isEqualTo("south")

        // Transitioning back to provisional hides rows again; clearing restores them.
        queries.datasetProvisional(SALES)
        queries.isDatasetProvisional(SALES).assert().isTrue()
        queries.of(acme).datasets<SaleRow>(SALES).count(countQuery { }).count.assert().isEqualTo(0L)
        queries.datasetProvisional(SALES, false)
        queries.isDatasetProvisional(SALES).assert().isFalse()

        // Unavailable: queries and describe fail with wow.query.dataset-unavailable (409).
        queries.datasetUnavailable(SALES, "needs revision")
        assertThrows<WowProblemException> {
            queries.of(acme).datasets<SaleRow>(SALES).list(listQuery { }).toList()
        }.let { problem ->
            problem.code.assert().isEqualTo(FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
            problem.status.assert().isEqualTo(409)
            problem.message.assert().contains("needs revision")
        }
        assertThrows<WowProblemException> {
            queries.describeDataset(SALES, acme)
        }.code.assert().isEqualTo(FrameworkCodes.QUERY_DATASET_UNAVAILABLE)

        // Clearing unavailable restores normal querying.
        queries.datasetUnavailable(SALES, null)
        queries.of(acme).datasets<SaleRow>(SALES).count(countQuery { }).count.assert().isEqualTo(1L)
    }

    @Test
    fun `datasets should support empty defaults and initial unavailable reason`(): Unit = runBlocking {
        val queries = memoryQueries()
        val acme = Caller.of(tenantId = "acme")
        val emptyDeclared = QueryDataset.of(AggregateType("shop", "empty_one")) {
            tenant("tenantId")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", 42))
            field("id") { types(QueryValueType.STRING) }
            field("tenantId") { types(QueryValueType.STRING) }
        }
        assertThrows<IllegalArgumentException> { MemoryDatasetBindings().binding(emptyDeclared) }
        queries.dataset(emptyDeclared)
        queries.dataset(DatasetName.of("shop", "empty_two")) {
            tenant("tenantId")
            identity("id")
            field("id") { types(QueryValueType.STRING) }
            field("tenantId") { types(QueryValueType.STRING) }
        }
        queries.dataset("shop", "offline_start", unavailable = "backfilling") {
            tenant("tenantId")
            identity("id")
            field("id") { types(QueryValueType.STRING) }
            field("tenantId") { types(QueryValueType.STRING) }
        }
        queries.of(acme).datasets("shop", "empty_one").count(countQuery { }).count.assert().isEqualTo(0L)
        queries.of(acme).datasets("shop", "empty_two").count(countQuery { }).count.assert().isEqualTo(0L)
        assertThrows<WowProblemException> {
            queries.describeDataset("shop", "offline_start", acme)
        }.message.assert().contains("backfilling")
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
            givenDataset(SALES, defaultSales()) {
                tenant("tenantId")
                identity("id")
                field("id") { types(QueryValueType.STRING) }
                field("tenantId") { types(QueryValueType.STRING) }
                field("region") { types(QueryValueType.STRING) }
                field("amount") { types(QueryValueType.INTEGER) }
                field("eventTime") { types(QueryValueType.INTEGER) }
            }
            whenEvent(event) {
                expectCommand(AlertHighVolume("east", 350L), to = STOCK.ref("acme", "east"))
            }
        }

        val observedCounts = mutableListOf<Long>()
        val reactor = ProcessorBinding.react("SalesWatcher", "onOrderPlaced", OrderPlaced::class.java) { _, context ->
            observedCounts += context.queries.datasets("shop", "sales").count(countQuery { }).count
        }
        val explicitDataset = QueryDataset.of(AggregateType("shop", "sales")) {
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
            givenDataset(explicitDataset, defaultSales())
            whenEvent(event) { expectNoError() }
        }
        observedCounts.assert().containsExactly(3L)
    }

    @Test
    fun `processor specs should support givenDataset overloads with default empty rows`() {
        class OrderPlaced(val region: String)
        val observedCounts = mutableListOf<Long>()
        val reactor = ProcessorBinding.react("SalesWatcher", "onOrderPlaced", OrderPlaced::class.java) { _, context ->
            observedCounts += context.queries.datasets("shop", "sales").count(countQuery { }).count
        }
        val event = stateEvent(AggregateType("shop", "order").ref("acme", "o-1"), OrderPlaced("east"), "placed")
        val explicitDataset = QueryDataset.of(AggregateType("shop", "sales")) {
            tenant("tenantId")
            identity("id")
            field("id") { types(QueryValueType.STRING) }
            field("tenantId") { types(QueryValueType.STRING) }
        }
        reactorSpec(listOf(reactor)) {
            givenDataset(explicitDataset)
            whenEvent(event) { expectNoError() }
        }
        reactorSpec(listOf(reactor)) {
            givenDataset(SALES) {
                tenant("tenantId")
                identity("id")
                field("id") { types(QueryValueType.STRING) }
                field("tenantId") { types(QueryValueType.STRING) }
            }
            whenEvent(event) { expectNoError() }
        }
        observedCounts.assert().containsExactly(0L, 0L)
    }

    @Test
    fun `unregistered datasets and non-object rows should be rejected clearly`(): Unit = runBlocking {
        val queries = memoryQueries()
        val missing = DatasetName.of("shop", "missing")
        assertThrows<IllegalArgumentException> {
            queries.of(Caller.of(tenantId = "acme")).datasets<ObjectNode>(missing)
        }
        assertThrows<IllegalArgumentException> { queries.describeDataset(missing) }
        assertThrows<IllegalArgumentException> { queries.isDatasetProvisional(missing) }
        assertThrows<IllegalArgumentException> { queries.datasetRows(missing, mapOf("id" to "1")) }
        assertThrows<IllegalArgumentException> { queries.datasetUnavailable(missing, "offline") }
        assertThrows<IllegalArgumentException> { queries.datasetProvisional(missing, true) }
        assertThrows<IllegalArgumentException> {
            queries.dataset(SALES, rows = listOf("not-an-object")) {
                tenant("tenantId")
                field("tenantId") { types(QueryValueType.STRING) }
            }
        }.message.assert().contains("JSON object")
    }

    private companion object {
        val SALES: DatasetName = DatasetName.of("shop", "sales")
    }
}
