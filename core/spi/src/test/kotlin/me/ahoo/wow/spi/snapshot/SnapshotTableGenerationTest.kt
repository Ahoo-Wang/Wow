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

package me.ahoo.wow.spi.snapshot

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A snapshot table's generation (#7251): 1 or more, and a store that does not renew answers that it cannot. */
class SnapshotTableGenerationTest {
    /** A control plane that implements what it must and nothing more; its marks are kept, one each test. */
    private class Minimal : SnapshotRebuildStore {
        val marks = mutableListOf<List<Any?>>()

        override suspend fun rewrite(snapshot: SnapshotRecord): Boolean = error("not asked")

        override suspend fun markStale(ref: AggregateRef): Boolean = error("not asked")

        override suspend fun pending(
            type: AggregateType,
            revision: Int,
            after: AggregateRef?,
            limit: Int,
        ): List<AggregateRef> = error("not asked")

        override suspend fun table(type: AggregateType): SnapshotTable? = error("not asked")

        override suspend fun claim(type: AggregateType, revision: Int, fill: SnapshotFill, lower: Boolean): SnapshotTable =
            error("not asked")

        override suspend fun mark(
            type: AggregateType,
            revision: Int,
            rebuilding: Boolean?,
            backfilled: Boolean?,
        ): SnapshotTable? = SnapshotTable.of(revision, fill = SnapshotFill.BACKFILL).also {
            marks += listOf(type, revision, rebuilding, backfilled)
        }
    }

    @Test
    fun `a store that does not renew should answer that it cannot`(): Unit = runBlocking {
        Minimal().renew(AggregateType("shop", "order"), 2).assert().isNull()
    }

    @Test
    fun `a store that does not renew should mark a backfill at its revision alone`(): Unit = runBlocking {
        val order = AggregateType("shop", "order")
        val minimal = Minimal()
        minimal.markBackfilled(order, 2, 1).assert().isEqualTo(SnapshotTable.of(2, fill = SnapshotFill.BACKFILL))
        minimal.marks.assert().containsExactly(listOf(order, 2, null, true))
    }

    @Test
    fun `a store that does not override the mark should mark nothing above generation 1`(): Unit = runBlocking {
        // A store that renews and forgets the mark: a renewed table stays not caught up, marked at no generation.
        val minimal = Minimal()
        minimal.markBackfilled(AggregateType("shop", "order"), 2, 2).assert().isNull()
        minimal.marks.assert().isEmpty()
    }

    @Test
    fun `a table's generation should start at 1`() {
        SnapshotTable.of(1, fill = SnapshotFill.BACKFILL).generation.assert().isEqualTo(1)
        assertThrows<IllegalArgumentException> { SnapshotTable.of(1, fill = SnapshotFill.BACKFILL, generation = 0) }
    }
}
