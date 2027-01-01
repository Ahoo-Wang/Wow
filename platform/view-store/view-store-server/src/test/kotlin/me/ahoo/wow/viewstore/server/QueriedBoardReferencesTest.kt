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

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CursorPage
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.RowQueries
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.api.ViewStoreContract
import me.ahoo.wow.viewstore.domain.view.BoardReference
import me.ahoo.wow.viewstore.domain.view.BoardReferences
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tools.jackson.databind.node.ObjectNode

/**
 * The shared-dashboard check of a claim reads every dashboard, a keyset page at a time, and only their panels
 * (review A3-18): a reference on the last page of many is found. The stored system dashboards are read too: every
 * reader sees them, as a shared one (D486 ④). Only the ones the caller's space may read are named.
 */
class QueriedBoardReferencesTest {
    private val asked = mutableListOf<CursorQuery>()

    private val view = ViewStoreContract.View.TYPE

    /** The tenant and the owner [this] query's filter names. */
    private fun CursorQuery.scope(): Pair<String, String> {
        val operands = (filter as AndFilter).operands
        return operands.filterIsInstance<TenantIdFilter>().single().value to
            operands.filterIsInstance<OwnerIdFilter>().single().value
    }

    /**
     * [total] shared dashboards, the last one referencing `v-1`, served [QueriedBoardReferences.PAGE] at a time; and
     * the stored system dashboards [system], served in one page.
     */
    private fun dashboards(
        total: Int,
        system: List<ObjectNode> = emptyList(),
        freshness: ReadFreshness = ReadFreshness.CURRENT,
    ): NodeQueryApi {
        val rows = mockk<RowQueries<ObjectNode>> {
            coEvery { cursor(any()) } answers {
                val query = firstArg<CursorQuery>()
                asked += query
                if (query.scope().first == ViewStoreContext.SYSTEM_TENANT_ID) {
                    return@answers CursorPage.of(system, null)
                }
                val from = query.cursor?.toInt() ?: 0
                val until = minOf(total, from + checkNotNull(query.size))
                val list = (from until until).map { board(it, referencing = if (it == total - 1) "v-1" else "v-other") }
                CursorPage.of(list, until.takeIf { it < total }?.toString())
            }
        }
        return viewQueries(rows, freshness)
    }

    /** The [shared] dashboards of the tenant and the stored [system] ones, each served in one page. */
    private fun served(
        shared: List<ObjectNode>,
        system: List<ObjectNode> = emptyList(),
        freshness: ReadFreshness = ReadFreshness.CURRENT,
    ): NodeQueryApi {
        val rows = mockk<RowQueries<ObjectNode>> {
            coEvery { cursor(any()) } answers {
                val tenantId = firstArg<CursorQuery>().scope().first
                CursorPage.of(if (tenantId == ViewStoreContext.SYSTEM_TENANT_ID) system else shared, null)
            }
        }
        return viewQueries(rows, freshness)
    }

    private fun board(index: Int, referencing: String): ObjectNode {
        val record = WowJson.mapper.createObjectNode().put("aggregateId", "b-$index")
        val state = record.putObject("state").put("title", "Board $index")
        state.putObject("config").putArray("panels").addObject().put("instanceId", referencing)
        return record
    }

    @Test
    fun `a reference past the first page should be found, every page read for its panels alone`(): Unit =
        runBlocking {
            val total = QueriedBoardReferences.PAGE * 2 + 5
            val api = dashboards(total)
            val references = QueriedBoardReferences { api }
            val found = references.referencingBoards("t", "app", "v-1", null)
            found.assert().isEqualTo(BoardReferences(listOf(BoardReference("b-${total - 1}", "Board ${total - 1}"))))
            // Three pages of shared dashboards, then the stored system ones.
            asked.size.assert().isEqualTo(4)
            asked.map { it.size }.toSet().assert().containsExactly(QueriedBoardReferences.PAGE)
            asked.first().projection.include.map { it.path }.assert()
                .containsExactly("aggregateId", "spaceId", "state.title", "state.config")
            references.referencingBoards("t", "app", "v-none", null).isEmpty.assert().isTrue()
        }

    @Test
    fun `a stored system dashboard should count as a shared one`(): Unit = runBlocking {
        val system = board(0, referencing = "v-1").put("aggregateId", "s-0")
        val api = dashboards(1, system = listOf(system, board(1, referencing = "v-other")))
        val found = QueriedBoardReferences { api }.referencingBoards("t", "app", "v-1", null)
        found.visible.map { it.id to it.title }.assert().containsExactly("b-0" to "Board 0", "s-0" to "Board 0")
        found.hasHidden.assert().isFalse()
        asked.map { it.scope() }.assert().containsExactly(
            "t" to ViewStoreContext.SHARED_OWNER_ID,
            ViewStoreContext.SYSTEM_TENANT_ID to ViewStoreContext.SYSTEM_OWNER_ID,
        )
    }

    @Test
    fun `only the shared dashboards of the caller's space should be named, the others only told of`(): Unit =
        runBlocking {
            val own = board(1, referencing = "v-1").put("spaceId", "space-a")
            val other = board(2, referencing = "v-1").put("spaceId", "space-b")
            val unspaced = board(3, referencing = "v-1").putNull("spaceId")
            val absent = board(4, referencing = "v-1")
            val references = QueriedBoardReferences { served(listOf(own, other, unspaced, absent)) }
            // A caller that names a space reads that space's dashboards alone.
            references.referencingBoards("t", "app", "v-1", "space-a").assert()
                .isEqualTo(BoardReferences(listOf(BoardReference("b-1", "Board 1")), hasHidden = true))
            references.referencingBoards("t", "app", "v-1", "space-c").assert()
                .isEqualTo(BoardReferences(emptyList(), hasHidden = true))
            // One that names none compares none.
            val all = references.referencingBoards("t", "app", "v-1", null)
            all.visible.map { it.id }.assert().containsExactly("b-1", "b-2", "b-3", "b-4")
            all.hasHidden.assert().isFalse()
            // Each of another space, of none, and of no such field hides alone.
            listOf(other, unspaced, absent).forEach { hidden ->
                QueriedBoardReferences { served(listOf(hidden)) }.referencingBoards("t", "app", "v-1", "space-a")
                    .assert().isEqualTo(BoardReferences(hasHidden = true))
            }
            // One that does not show the view is nothing to tell of.
            val unrelated = board(5, referencing = "v-other").put("spaceId", "space-b")
            QueriedBoardReferences { served(listOf(unrelated)) }.referencingBoards("t", "app", "v-1", "space-a")
                .isEmpty.assert().isTrue()
        }

    @Test
    fun `a dashboard's reference to itself should count neither as a visible nor as a hidden one`(): Unit =
        runBlocking {
            val itself = board(1, referencing = "b-1")
            val shared = QueriedBoardReferences { served(listOf(itself.deepCopy().put("spaceId", "space-b"))) }
            shared.referencingBoards("t", "app", "b-1", "space-a").assert().isEqualTo(BoardReferences())
            shared.referencingBoards("t", "app", "b-1", "space-b").assert().isEqualTo(BoardReferences())
            shared.referencingBoards("t", "app", "b-1", null).assert().isEqualTo(BoardReferences())
            QueriedBoardReferences { served(emptyList(), system = listOf(itself)) }
                .referencingBoards("t", "app", "b-1", "space-a").assert().isEqualTo(BoardReferences())
        }

    @Test
    fun `a stored system dashboard should be named to a caller of any space`(): Unit = runBlocking {
        val system = listOf(
            board(1, referencing = "v-1"),
            board(2, referencing = "v-1").put("spaceId", "space-b"),
        )
        QueriedBoardReferences { served(emptyList(), system) }.referencingBoards("t", "app", "v-1", "space-a")
            .assert().isEqualTo(
                BoardReferences(listOf(BoardReference("b-1", "Board 1"), BoardReference("b-2", "Board 2"))),
            )
    }

    @Test
    fun `a node without snapshot queries should know of no reference`(): Unit = runBlocking {
        // Nor can it say that there is none: the claim is not decided.
        assertThrows<StorageUnavailableException> {
            QueriedBoardReferences { unservedViewQueries() }.referencingBoards("t", "app", "v-1", "space-a")
        }
    }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class, names = ["REBUILDING", "BEHIND"])
    fun `no dashboard found while the snapshots may miss one should fail`(freshness: ReadFreshness): Unit =
        runBlocking {
            val unrelated = listOf(board(1, referencing = "v-other"))
            val references = QueriedBoardReferences { served(unrelated, unrelated, freshness) }
            assertThrows<StorageUnavailableException> { references.referencingBoards("t", "app", "v-1", null) }
                .message.assert().contains(freshness.wire)
        }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class, names = ["REBUILDING", "BEHIND"])
    fun `a dashboard found should be answered though the snapshots may miss another`(freshness: ReadFreshness): Unit =
        runBlocking {
            val board = board(1, referencing = "v-1").put("spaceId", "space-b")
            QueriedBoardReferences { served(listOf(board), emptyList(), freshness) }
                .referencingBoards("t", "app", "v-1", "space-a").assert().isEqualTo(BoardReferences(hasHidden = true))
            QueriedBoardReferences { served(emptyList(), listOf(board), freshness) }
                .referencingBoards("t", "app", "v-1", "space-a").visible.map { it.id }.assert().containsExactly("b-1")
            val total = QueriedBoardReferences.PAGE + 1
            QueriedBoardReferences { dashboards(total, freshness = freshness) }
                .referencingBoards("t", "app", "v-1", null).visible.map { it.id }.assert()
                .containsExactly("b-${total - 1}")
        }

    @Test
    fun `no dashboard found where the freshness is not known should be none`(): Unit = runBlocking {
        QueriedBoardReferences { served(emptyList(), freshness = ReadFreshness.UNKNOWN) }
            .referencingBoards("t", "app", "v-1", null).assert().isEqualTo(BoardReferences())
    }

    @Test
    fun `a query the node got wrong should fail, not pass for a node without queries`(): Unit = runBlocking {
        val wrong = mockk<NodeQueryApi> {
            every { trusted().observing(any()).snapshots(view) } throws IllegalArgumentException("wrong")
        }
        assertThrows<IllegalArgumentException> {
            QueriedBoardReferences { wrong }.referencingBoards("t", "app", "v-1", null)
        }
    }
}
