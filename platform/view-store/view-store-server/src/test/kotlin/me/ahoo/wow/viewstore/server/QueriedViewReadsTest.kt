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

package me.ahoo.wow.viewstore.server

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Positioned
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.RowQueries
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.viewstore.api.ViewAudience
import me.ahoo.wow.viewstore.api.ViewKind
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.domain.view.ViewStoreRoutes
import me.ahoo.wow.viewstore.server.system.ConfiguredSystemViews
import me.ahoo.wow.viewstore.server.system.StoredSystemViews
import me.ahoo.wow.viewstore.server.system.SystemViewProperties
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tools.jackson.databind.node.ObjectNode

/**
 * [QueriedViewReads] enforces tenant, id, owner, appId, and spaceId when reading saved views through trusted queries, and
 * takes no view for missing where the snapshots may miss it.
 */
class QueriedViewReadsTest {
    private val systemViews = StoredSystemViews(ConfiguredSystemViews(emptyList())) { null }

    private fun snapshotRow(id: String, ownerId: String, kind: String = "record"): ObjectNode {
        val row = WowJson.mapper.createObjectNode()
            .put("aggregateId", id)
            .put("ownerId", ownerId)
            .put("version", 2)
        val state = row.putObject("state")
            .put("definitionId", "orders")
            .put("title", "Open orders")
            .put("kind", kind)
        state.putObject("config").put("kind", kind)
        return row
    }

    @Test
    fun `savedViews should filter by spaceId when provided and omit SpaceIdFilter when null`(): Unit = runBlocking {
        val captured = mutableListOf<ListQuery>()
        val rows = mockk<RowQueries<ObjectNode>> {
            every { list(any()) } answers {
                captured += firstArg<ListQuery>()
                flowOf(snapshotRow("v1", "alice"))
            }
        }
        val api = viewQueries(rows)
        val reads = QueriedViewReads(systemViews) { api }

        val inSpace = reads.savedViews("t1", "console", "v1", setOf("alice", "(shared)"), spaceId = "space-a")
        inSpace.size.assert().isEqualTo(1)
        inSpace.single().let { entry ->
            entry.id.assert().isEqualTo("v1")
            entry.scope.assert().isEqualTo(ViewAudience.PERSONAL)
            entry.kind.assert().isEqualTo(ViewKind.RECORD)
            entry.version.assert().isEqualTo(2)
        }
        val withSpaceOperands = (captured[0].filter as AndFilter).operands
        withSpaceOperands.filterIsInstance<SpaceIdFilter>().map { it.value }.assert().containsExactly("space-a")

        reads.savedViews("t1", "console", "v1", setOf("alice"), spaceId = null)
        val withoutSpaceOperands = (captured[1].filter as AndFilter).operands
        withoutSpaceOperands.filterIsInstance<SpaceIdFilter>().assert().isEmpty()
    }

    @Test
    fun `savedViews should fail when queries are unavailable or unserved`(): Unit = runBlocking {
        listOf<NodeQueryApi?>(null, unservedViewQueries()).forEach { api ->
            assertThrows<StorageUnavailableException> {
                QueriedViewReads(systemViews) { api }
                    .savedViews("t1", "console", "v1", setOf("alice"), spaceId = "space-a")
            }
        }
    }

    /** The rows of the views' snapshots, [saved] by id: the filters keep to what the reader may see, as a store does. */
    private fun rowsOf(vararg saved: ObjectNode): RowQueries<ObjectNode> = mockk {
        fun matching(query: ListQuery): List<ObjectNode> {
            val operands = (query.filter as AndFilter).operands
            val id = operands.filterIsInstance<IdFilter>().singleOrNull()?.value
            val space = operands.filterIsInstance<SpaceIdFilter>().singleOrNull()?.value
            val system = operands.filterIsInstance<TenantIdFilter>().single().value == ViewStoreContext.SYSTEM_TENANT_ID
            return saved.filter { row ->
                (id == null || row["aggregateId"].asString() == id) &&
                    (space == null || row["spaceId"]?.asString() == space) &&
                    system == (row["ownerId"].asString() == ViewStoreContext.SYSTEM_OWNER_ID)
            }
        }
        every { list(any()) } answers { matching(firstArg()).asFlow() }
        every { stream(any(), any()) } answers { matching(firstArg()).map { Positioned.of(it, null) }.asFlow() }
    }

    private val configured = ConfiguredSystemViews(
        listOf(
            SystemViewProperties(
                id = "all",
                definitionId = "orders",
                title = "All",
                config = """{"kind":"analysis","filter":{"op":"and","children":[]},"groups":[],"metrics":[],""" +
                    """"sort":[],"table":{"columns":[]},"chart":{}}""",
            ),
        ),
    )

    /** The reads of a node whose snapshots of [saved] views are [freshness]. */
    private fun reads(freshness: ReadFreshness, vararg saved: ObjectNode): QueriedViewReads {
        val api = viewQueries(rowsOf(*saved), freshness)
        return QueriedViewReads(StoredSystemViews(configured) { api }) { api }
    }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class, names = ["REBUILDING", "BEHIND"])
    fun `a view the snapshots may miss should fail alike whether it is hidden or not there`(
        freshness: ReadFreshness,
    ): Unit = runBlocking {
        val reads = reads(freshness, snapshotRow("v1", "alice").put("spaceId", "space-b"))
        val refusals = listOf("v1", "v-none").map { id ->
            assertThrows<StorageUnavailableException> {
                reads.savedViews("t1", "console", id, setOf("alice"), spaceId = "space-a")
            }.message
        }
        refusals.toSet().assert().containsExactly("View snapshots are ${freshness.wire}; retry once caught up.")
        // One that is found is answered, though another may be missing.
        reads.savedViews("t1", "console", "v1", setOf("alice"), spaceId = "space-b").assert().hasSize(1)
    }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class, names = ["REBUILDING", "BEHIND"])
    fun `a system view should open by its route while the snapshots are behind, configured or stored`(
        freshness: ReadFreshness,
    ): Unit = runBlocking {
        val reads = reads(freshness, snapshotRow("kept", ViewStoreContext.SYSTEM_OWNER_ID))
        listOf("all", "kept").forEach { id ->
            reads.savedViews("t1", "console", id, setOf("alice"), spaceId = null).assert().describedAs(id).isEmpty()
            val view = ViewStoreRoutes(reads).view(call(), id)
            view.id.assert().isEqualTo(id)
            view.scope.assert().isEqualTo(ViewAudience.SYSTEM)
        }
        assertThrows<StorageUnavailableException> { ViewStoreRoutes(reads).view(call(), "v-none") }
    }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class, names = ["CURRENT", "UNKNOWN"])
    fun `a view that is not there should be none where the snapshots are not known to miss one`(
        freshness: ReadFreshness,
    ): Unit = runBlocking {
        reads(freshness).savedViews("t1", "console", "v-none", setOf("alice"), spaceId = null).assert().isEmpty()
    }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class)
    fun `each read should tell how fresh the snapshots it answers from are`(
        freshness: ReadFreshness,
    ): Unit = runBlocking {
        val reads = reads(freshness, snapshotRow("v1", "alice"), snapshotRow("kept", ViewStoreContext.SYSTEM_OWNER_ID))
        val told = mutableListOf<ReadFreshness>()
        val listener = FreshnessListener { told += it }
        reads.savedViews("t1", "console", "v1", setOf("alice"), spaceId = null, listener).assert().hasSize(1)
        told.assert().containsExactly(freshness)
        // None of a system view's id is saved: where one may be missed, the check that lets it pass tells its own too.
        listOf("all", "kept").forEach { id ->
            told.clear()
            reads.savedViews("t1", "console", id, setOf("alice"), spaceId = null, listener).assert().isEmpty()
            told.assert().describedAs(id).hasSize(if (mayMiss(freshness)) 2 else 1).containsOnly(freshness)
        }
        listOf("all", "kept").forEach { id ->
            told.clear()
            reads.systemView("t1", "console", id, listener)!!.id.assert().isEqualTo(id)
            told.assert().describedAs(id).containsExactly(freshness)
        }
        told.clear()
        reads.systemViews("t1", "console", null, listener).map { it.id }.assert().containsExactly("all", "kept")
        told.assert().containsExactly(freshness)
    }

    /** Whether snapshots of [freshness] are known to miss some views, so that none found is checked or refused. */
    private fun mayMiss(freshness: ReadFreshness): Boolean =
        freshness == ReadFreshness.REBUILDING || freshness == ReadFreshness.BEHIND

    @ParameterizedTest
    @EnumSource(ReadFreshness::class)
    fun `a view read by its route should tell the call how fresh its snapshots are, saved or system`(
        freshness: ReadFreshness,
    ): Unit = runBlocking {
        val reads = reads(freshness, snapshotRow("v1", "alice"), snapshotRow("kept", ViewStoreContext.SYSTEM_OWNER_ID))
        // A saved view is answered by one read; a system view after the saved views are found to hold none, and where
        // they may miss one, after the check that lets it pass.
        val systemReads = if (mayMiss(freshness)) 3 else 2
        mapOf("v1" to 1, "all" to systemReads, "kept" to systemReads).forEach { (id, queried) ->
            val told = mutableListOf<ReadFreshness>()
            ViewStoreRoutes(reads).view(call { told += it }, id).id.assert().isEqualTo(id)
            told.assert().describedAs(id).hasSize(queried).containsOnly(freshness)
        }
        val told = mutableListOf<ReadFreshness>()
        ViewStoreRoutes(reads).systemViews(call { told += it }, null).views.assert().hasSize(2)
        told.assert().containsExactly(freshness)
    }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class, names = ["REBUILDING", "BEHIND"])
    fun `a read refused as unavailable should tell no freshness`(freshness: ReadFreshness): Unit = runBlocking {
        val reads = reads(freshness)
        val told = mutableListOf<ReadFreshness>()
        val listener = FreshnessListener { told += it }
        assertThrows<StorageUnavailableException> {
            reads.savedViews("t1", "console", "v-none", setOf("alice"), spaceId = null, listener)
        }
        assertThrows<StorageUnavailableException> { reads.systemView("t1", "console", "v-none", listener) }
        assertThrows<StorageUnavailableException> { ViewStoreRoutes(reads).view(call(listener), "v-none") }
        told.assert().isEmpty()
    }

    /** The reads of a node that holds no stored view, whose snapshots are as [each] says at one read after another. */
    private fun readsInTurn(vararg each: ReadFreshness): QueriedViewReads {
        val turns = each.map { viewQueries(rowsOf(), it) }.iterator()
        return QueriedViewReads(StoredSystemViews(configured) { turns.next() }) { turns.next() }
    }

    @Test
    fun `a system view read by its route should tell the worst of its reads, the check's among them`(): Unit =
        runBlocking {
            // The saved views, the check that lets the system view pass, and the read of the system view.
            val reads = readsInTurn(ReadFreshness.REBUILDING, ReadFreshness.BEHIND, ReadFreshness.CURRENT)
            val told = mutableListOf<ReadFreshness>()
            ViewStoreRoutes(reads).view(call { told += it }, "all").id.assert().isEqualTo("all")
            told.assert().containsExactly(ReadFreshness.REBUILDING, ReadFreshness.BEHIND, ReadFreshness.CURRENT)
            told.reduce { worst, next -> worst.worse(next) }.assert().isEqualTo(ReadFreshness.BEHIND)
        }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class)
    fun `a view refused as unavailable should tell nothing of the check that found no system view`(
        checked: ReadFreshness,
    ): Unit = runBlocking {
        val told = mutableListOf<ReadFreshness>()
        assertThrows<StorageUnavailableException> {
            ViewStoreRoutes(readsInTurn(ReadFreshness.REBUILDING, checked)).view(call { told += it }, "v-none")
        }
        told.assert().isEmpty()
    }

    /** A route call of the user `alice` in the application the reads above name, its freshness told to [listener]. */
    private fun call(listener: FreshnessListener = FreshnessListener { }): RouteCall {
        val alice = Caller.of(
            tenantId = "t1",
            scope = Scope(ownerId = "alice"),
            attributes = mapOf(Caller.APP to listOf("console")),
        )
        return mockk {
            every { caller } returns alice
            every { tenantId } returns alice.tenantId
            every { scope } returns alice.scope
            every { freshness } returns listener
        }
    }

    @Test
    fun `savedViews should decode an unknown future kind in a snapshot as UNKNOWN`(): Unit = runBlocking {
        val rows = mockk<RowQueries<ObjectNode>> {
            every { list(any()) } returns flowOf(snapshotRow("v-future", "alice", kind = "kanban"))
        }
        val api = viewQueries(rows)
        val reads = QueriedViewReads(systemViews) { api }

        val found = reads.savedViews("t1", "console", "v-future", setOf("alice"), spaceId = null)
        found.single().kind.assert().isEqualTo(ViewKind.UNKNOWN)
    }
}
