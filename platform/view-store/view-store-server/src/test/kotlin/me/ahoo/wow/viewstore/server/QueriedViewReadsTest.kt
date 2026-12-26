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

package me.ahoo.wow.viewstore.server

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.RowQueries
import me.ahoo.wow.query.read.QueryNotServedException
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.viewstore.api.ViewAudience
import me.ahoo.wow.viewstore.api.ViewKind
import me.ahoo.wow.viewstore.api.ViewStoreContract
import me.ahoo.wow.viewstore.server.system.ConfiguredSystemViews
import me.ahoo.wow.viewstore.server.system.StoredSystemViews
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

/** [QueriedViewReads] enforces tenant, id, owner, appId, and spaceId when reading saved views through trusted queries. */
class QueriedViewReadsTest {
    private val view = ViewStoreContract.View.TYPE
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
        val api = mockk<NodeQueryApi> {
            every { trusted().snapshots(view).dynamic(ObjectNode::class.java) } returns rows
        }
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
    fun `savedViews should return empty when queries are unavailable or unserved`(): Unit = runBlocking {
        QueriedViewReads(systemViews) { null }
            .savedViews("t1", "console", "v1", setOf("alice"), spaceId = "space-a")
            .assert().isEmpty()

        val unserved = mockk<NodeQueryApi> {
            every { trusted().snapshots(view) } throws QueryNotServedException(QueryModelRef.Snapshot(view))
        }
        QueriedViewReads(systemViews) { unserved }
            .savedViews("t1", "console", "v1", setOf("alice"), spaceId = "space-a")
            .assert().isEmpty()
    }

    @Test
    fun `savedViews should decode an unknown future kind in a snapshot as UNKNOWN`(): Unit = runBlocking {
        val rows = mockk<RowQueries<ObjectNode>> {
            every { list(any()) } returns flowOf(snapshotRow("v-future", "alice", kind = "kanban"))
        }
        val api = mockk<NodeQueryApi> {
            every { trusted().snapshots(view).dynamic(ObjectNode::class.java) } returns rows
        }
        val reads = QueriedViewReads(systemViews) { api }

        val found = reads.savedViews("t1", "console", "v-future", setOf("alice"), spaceId = null)
        found.single().kind.assert().isEqualTo(ViewKind.UNKNOWN)
    }
}
