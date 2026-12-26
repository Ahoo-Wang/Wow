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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.server

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceReference
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.analytics.catalog.testing.MemoryDatasetWarehouse
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouse
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouseConfiguration
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.runtime.node.ServiceNode
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows

/**
 * The analytics catalog on the memory backend, its warehouse in memory ([MemoryWarehouse]): an analyst's table
 * drafted and reviewed over HTTP, a Wow table adopted by the catalog's watcher, and who may do what.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AnalyticsCatalogServerTest {
    private val node = startCatalog(
        "wow.analytics.catalog.trusted-writers.wow_sink" to "shop",
        "wow.analytics.catalog.refresh-interval" to "200ms",
        "wow.analytics.catalog.datasets.refresh-interval" to "100ms",
        "wow.analytics.catalog.datasets.retention" to "1s",
        sources = listOf(MemoryWarehouseConfiguration::class.java),
    )
    private val warehouse = node.context.getBean(MemoryWarehouse::class.java)
    private val views = node.context.getBean(MemoryDatasetWarehouse::class.java)

    private val datasets = node.context.getBean(QueryDatasets::class.java)

    @AfterAll
    fun close() {
        node.close()
    }

    @Test
    fun `the server should run one node of the catalog and describe its routes`() {
        val serviceNode = node.context.getBean(ServiceNode::class.java)
        serviceNode.service.assert().isEqualTo("analytics-catalog-service")
        serviceNode.hostedContexts.assert().containsExactly(AnalyticsCatalogContext.NAME)
        val paths = node.get("/wow/openapi", Who.ADMIN).assertOk().json["paths"].propertyNames().toList()
        paths.assert().contains(
            "/analytics-catalog/source/{id}/draft-source",
            "/analytics-catalog/source/{id}/revise-source",
            "/analytics-catalog/source/{id}/review-source-sensitivity",
            "/analytics-catalog/source/{id}/mark-source-reviewed",
            "/analytics-catalog/source/{id}/approve-sensitivity-change",
            CatalogNode.QUERY,
        )
        // The test's warehouse in place of the ClickHouse one, which has no client here.
        node.context.getBean(WarehouseCatalog::class.java).assert().isSameAs(warehouse)
    }

    @Test
    fun `an analyst's table should be drafted, revised, reviewed and marked reviewed by an administrator`() {
        warehouse.put(ORDERS)
        val id = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, ORDERS.name)
        val draft = """{"database":"${MemoryWarehouse.DATABASE}","table":"${ORDERS.name}"}"""
        node.command(id, "draft-source", draft, Who.VIEWER).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        node.command(id, "draft-source", draft, Who.EDITOR).assertOk()
        node.command(id, "mark-source-reviewed", "{}", Who.EDITOR).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        node.command(id, "mark-source-reviewed", "{}", ifMatch = node.sourceVersionTag(id))
            .assertProblem(CONFLICT, "analytics.catalog.incomplete")
        node.command(id, "revise-source", """{"tenantColumn":"tenant"}""", Who.EDITOR).assertOk()
        node.command(
            id,
            "review-source-sensitivity",
            """{"fields":[{"path":"tenant"},{"path":"phone","level":"display","keepPrefix":3}]}""",
        ).assertOk()
        node.command(id, "mark-source-reviewed", "{}", Who.APPROVER, ifMatch = node.sourceVersionTag(id)).assertOk()
        looked()
        val state = node.state(id)["state"]
        state["status"].asString().assert().isEqualTo("REVIEWED")
        state["kind"].asString().assert().isEqualTo("ANALYST")
        state["tenantColumn"].asString().assert().isEqualTo("tenant")

        // The sources are read by the catalog's roles only.
        val ids = node.sources().assertOk().json["list"].values().map { it["aggregateId"].asString() }
        ids.assert().contains(id)
        // Anyone else may not read them (UI-35): the query is right, the caller is not one of the catalog's readers.
        node.sources(Who.NOBODY_IN_PARTICULAR).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        node.get("/analytics-catalog/source/$id/state", Who.NOBODY_IN_PARTICULAR)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        // The table dropped: the watcher marks its source missing.
        warehouse.tables.remove("${MemoryWarehouse.DATABASE}.${ORDERS.name}")
        eventually("the dropped table seen") { node.state(id)["state"]["missing"].asBoolean() }
        node.command(id, "mark-source-reviewed", "{}", ifMatch = node.sourceVersionTag(id))
            .assertProblem(CONFLICT, "analytics.catalog.table-missing")
        warehouse.put(ORDERS)
        eventually("the table back") { !node.state(id)["state"]["missing"].asBoolean() }
        // A reference to an aggregate the catalog does not know.
        node.command(
            id,
            "revise-source",
            """{"tenantColumn":"tenant","references":[{"path":"phone","context":"crm","aggregate":"member"}]}""",
        ).assertProblem(BAD_REQUEST, "analytics.catalog.unknown-aggregate")
    }

    @Test
    fun `the watcher should adopt a trusted Wow table, whose lower protection only an approver accepts`() {
        warehouse.put(STATE)
        warehouse.rows += row(listOf(PHONE, CARD), "2026-10-19 10:00:00.000")
        val id = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, STATE.name)
        eventually("the Wow table adopted") {
            node.get("/analytics-catalog/source/$id/state", Who.VIEWER).status == OK
        }
        val adopted = node.state(id)["state"]
        adopted["kind"].asString().assert().isEqualTo("WOW")
        adopted["enrichment"]["writer"].asString().assert().isEqualTo("wow_sink")
        // Another table may now refer to the aggregate the Wow table is of.
        warehouse.put(MEMBERS)
        val members = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, MEMBERS.name)
        node.command(members, "draft-source", """{"database":"${MemoryWarehouse.DATABASE}","table":"members"}""")
            .assertOk()
        node.command(
            members,
            "revise-source",
            """{"tenantColumn":"tenant","references":[{"path":"order_id","context":"shop","aggregate":"order"}]}""",
        ).assertOk()

        // A newer row without the card: kept, pending an approver's review.
        warehouse.rows += row(listOf(PHONE), "2026-10-19 11:00:00.000", fingerprint = "f-2")
        eventually("the lower row seen") {
            node.state(id)["state"]["pending"].values().map { it.asString() }.contains(CARD.path)
        }
        val pendingKeys = """{"keys":["${CARD.path}","state"]}"""
        node.command(id, "approve-sensitivity-change", pendingKeys, Who.ADMIN)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        node.command(id, "approve-sensitivity-change", pendingKeys, Who.APPROVER, ifMatch = node.sourceVersionTag(id))
            .assertOk()
        val approved = node.state(id)["state"]
        approved["pending"].values().assert().isEmpty()
        approved["sensitivity"].values().map { it["path"].asString() }.assert().doesNotContain(CARD.path)
        // An analyst's draft of a Wow table is refused, whoever tries.
        node.command(id, "draft-source", """{"database":"${MemoryWarehouse.DATABASE}","table":"${STATE.name}"}""")
            .status.assert().isEqualTo(CONFLICT)
    }

    @Test
    fun `the catalog's own commands should be internal, the watcher still syncing in process (X-63)`() {
        // The watcher, the recompilation saga and the retirement's schedule send them, no caller.
        node.context.getBean(Manifest::class.java).contexts.single().aggregates
            .flatMap { aggregate -> aggregate.commands.filter { it.internal }.map { it.name } }
            .assert().containsExactlyInAnyOrder("SyncSource", "RecompileDataset", "DropDatasetViews")
        warehouse.put(LEDGERS)
        val id = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, LEDGERS.name)
        val table = """{"database":"${MemoryWarehouse.DATABASE}","table":"${LEDGERS.name}"}"""
        node.command(id, "draft-source", table, Who.EDITOR).assertOk()

        // The public port serves none of their routes, to an administrator either: answered as an unknown path.
        val dataset = AnalyticsCatalogContext.datasetIdOf("shop", "ledgers")
        listOf(
            "/analytics-catalog/source/$id/sync-source" to table,
            "/analytics-catalog/source/sync-source" to table,
            "/analytics-catalog/dataset/$dataset/recompile-dataset" to "{}",
            "/analytics-catalog/dataset/$dataset/drop-dataset-views" to "{}",
        ).forEach { (path, body) ->
            val answer = node.post(path, body, Who.ADMIN)
            answer.status.assert().describedAs(answer.text).isEqualTo(NOT_FOUND)
            answer.json["detail"].asString().assert().isEqualTo("No route POST $path.")
        }
        val paths = node.get("/wow/openapi", Who.ADMIN).assertOk().json["paths"].propertyNames().toList()
        paths.filter { path -> INTERNAL_ACTIONS.any { path.endsWith(it) } }.assert().isEmpty()

        // The internal port takes them from a service's own call alone, and the catalog's roles still decide: a service
        // has none. A caller's request is refused one, by the client before it is sent (#7692).
        val sync = SyncSource(MemoryWarehouse.DATABASE, LEDGERS.name)
        val itself = Caller.ofService(CatalogNode.PEER_SERVICE, AnalyticsCatalogContext.TENANT_ID)
        val refused = assertThrows<CommandRejectedException> {
            runBlocking { node.peerCommands(itself).wait(sync, id) }
        }
        refused.code.assert().isEqualTo("wow.auth.forbidden")
        refused.result.error!!.message.assert().contains("may not analytics-catalog.source.SyncSource")
        val ada = Caller.of(tenantId = AnalyticsCatalogContext.TENANT_ID, subject = "ada")
        assertThrows<IllegalArgumentException> { runBlocking { node.peerCommands(ada).wait(sync, id) } }
            .message.assert().contains("Caller.ofService")

        // The watcher's refresh sends SyncSource in process: the table dropped, its source is marked missing, and back.
        looked()
        warehouse.tables.remove("${MemoryWarehouse.DATABASE}.${LEDGERS.name}")
        eventually("the dropped table synced") { node.state(id)["state"]["missing"].asBoolean() }
        warehouse.put(LEDGERS)
        eventually("the table back synced") { !node.state(id)["state"]["missing"].asBoolean() }
    }

    @Test
    fun `an editor should draft a dataset over a reviewed source, its definition checked against the catalog`() {
        warehouse.put(INVOICES)
        val source = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, INVOICES.name)
        node.command(source, "draft-source", """{"database":"${MemoryWarehouse.DATABASE}","table":"invoices"}""")
            .assertOk()
        node.command(source, "revise-source", """{"tenantColumn":"tenant"}""").assertOk()
        node.command(
            source,
            "review-source-sensitivity",
            """{"fields":[{"path":"tenant"},{"path":"phone","level":"display","keepPrefix":3}]}""",
        ).assertOk()
        node.command(source, "mark-source-reviewed", "{}", Who.APPROVER, ifMatch = node.sourceVersionTag(source))
            .assertOk()
        val id = AnalyticsCatalogContext.datasetIdOf("shop", "invoices")
        fun draft(column: String) = """{"context":"shop","name":"invoices","definition":{"sources":""" +
            """[{"alias":"i","sourceId":"$source"}],"subject":"i","columns":[{"name":"phone","from":"$column"}]}}"""
        node.datasetCommand(id, "draft-dataset", draft("i.phone"), Who.VIEWER)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        node.datasetCommand(id, "draft-dataset", draft("i.nothing"), Who.EDITOR)
            .assertProblem(BAD_REQUEST, "analytics.catalog.definition-invalid")
        node.datasetCommand(id, "draft-dataset", draft("i.phone"), Who.EDITOR).assertOk()
        val dataset = node.dataset(id)["state"]
        dataset["status"].asString().assert().isEqualTo("DRAFT")
        dataset["sources"].values().map { it.asString() }.assert().containsExactly(source)
        node.get("/actuator/health/readiness", Who.VIEWER).assertOk()

        // Published: its view created, the node serves it, masked as its lineage says.
        node.datasetCommand(id, "publish-dataset", "{}", Who.VIEWER).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        node.datasetCommand(id, "publish-dataset", "{}", Who.EDITOR).assertOk()
        views.created.keys.assert().containsExactly("wow_datasets.ds_shop_invoices_870565cd6e_v1")
        val publishedArtifact = views.created["wow_datasets.ds_shop_invoices_870565cd6e_v1"]
        val name = AggregateType("shop", "invoices")
        eventually("the dataset served") { datasets[name] != null }
        val served = datasets[name]!!
        served.storage["table"].asString().assert().isEqualTo("wow_datasets.ds_shop_invoices_870565cd6e_v1")
        served.scope.tenant.assert().isEqualTo(QueryField("tenant_id"))
        val phone = served.declaration.fields.getValue(QueryField("phone"))
        phone.maskRule.toString().assert().contains("DISPLAY").contains("prefix=3")

        // The phone column gone from its source: the dataset needs revision; its view still holds here (the views
        // are in memory), so it goes on serving. Once the view no longer holds, it is served unavailable.
        warehouse.put(INVOICES.copy(columns = INVOICES.columns.filter { it.name != "phone" }))
        eventually("the dataset needing revision") {
            node.dataset(id)["state"]["status"].asString() == "NEEDS_REVISION"
        }
        node.dataset(id)["state"]["problems"].values().single().asString().assert().contains("phone is not a column")
        node.dataset(id)["state"]["stillServing"].asBoolean().assert().isTrue()
        datasets[name]!!.unavailable.assert().isNull()
        views.created.remove("wow_datasets.ds_shop_invoices_870565cd6e_v1")
        warehouse.put(INVOICES.copy(uuid = "uuid-invoices-2", columns = INVOICES.columns.filter { it.name != "phone" }))
        eventually("the dataset served unavailable") { datasets[name]?.unavailable == "needs revision" }
        views.created["wow_datasets.ds_shop_invoices_870565cd6e_v1"] = checkNotNull(publishedArtifact)
        warehouse.put(INVOICES)
        eventually("the dataset served again") { datasets[name]?.let { it.unavailable == null } == true }

        // Retired: no longer served, its views dropped once the retention ends.
        node.datasetCommand(id, "retire-dataset", "{}", Who.EDITOR).assertOk()
        eventually("the dataset no longer served") { datasets[name] == null }
        eventually("the views dropped") { "wow_datasets.ds_shop_invoices_870565cd6e_v1" in views.dropped }
        eventually("the drop recorded") { node.dataset(id)["state"]["dropped"].asBoolean() }
    }

    /** Waits until the watcher has looked at the warehouse as it is now: a look begun since, and ended. */
    private fun looked() {
        val since = warehouse.listings.get()
        eventually("the watcher looked") { warehouse.listings.get() >= since + 2 }
    }

    private companion object {
        const val OK = 200
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val CONFLICT = 409

        /** The last segments of the routes of the catalog's internal commands. */
        val INTERNAL_ACTIONS = listOf("/sync-source", "/recompile-dataset", "/drop-dataset-views")

        val ORDERS = WarehouseTable(
            MemoryWarehouse.DATABASE,
            "orders",
            "uuid-orders",
            "MergeTree",
            listOf(SourceColumn("tenant", "String"), SourceColumn("phone", "String"), SourceColumn("total", "Int64")),
            TableReadMode.DIRECT,
        )
        val LEDGERS = WarehouseTable(
            MemoryWarehouse.DATABASE,
            "ledgers",
            "uuid-ledgers",
            "MergeTree",
            listOf(SourceColumn("tenant", "String"), SourceColumn("amount", "Int64")),
            TableReadMode.DIRECT,
        )
        val INVOICES = WarehouseTable(
            MemoryWarehouse.DATABASE,
            "invoices",
            "uuid-invoices",
            "MergeTree",
            listOf(SourceColumn("tenant", "String"), SourceColumn("phone", "String")),
            TableReadMode.DIRECT,
        )
        val MEMBERS = WarehouseTable(
            MemoryWarehouse.DATABASE,
            "members",
            "uuid-members",
            "MergeTree",
            listOf(SourceColumn("tenant", "UInt64"), SourceColumn("order_id", "UInt64")),
            TableReadMode.DIRECT,
        )
        val STATE = WarehouseTable(
            MemoryWarehouse.DATABASE,
            "shop__order__state",
            "uuid-state",
            "ReplacingMergeTree",
            listOf(SourceColumn("tenant_id", "String"), SourceColumn("state", "String")),
            TableReadMode.FINAL,
        )
        val PHONE = FieldSensitivity("state.phone", SensitivityLevel.DISPLAY)
        val CARD = FieldSensitivity("state.card", SensitivityLevel.CONFIDENTIAL)

        fun row(sensitive: List<FieldSensitivity>, writtenAt: String, fingerprint: String = "f-1"): CatalogRow =
            CatalogRow(
                database = STATE.database,
                table = STATE.name,
                tableUuid = STATE.uuid,
                role = "state",
                service = "shop-service",
                context = "shop",
                aggregate = "order",
                ownership = "OWNER",
                tenantColumn = "tenant_id",
                ownerColumn = "",
                spaceColumn = "",
                sensitive = sensitive,
                references = listOf(SourceReference("state.memberId", "crm", "member")),
                eventRevisions = emptyMap(),
                fingerprint = fingerprint,
                columnsHash = CatalogTrust.columnsHash(STATE.columns),
                columns = STATE.columns,
                writtenAt = writtenAt,
                writer = "wow_sink",
                access = "default",
            )
    }
}
