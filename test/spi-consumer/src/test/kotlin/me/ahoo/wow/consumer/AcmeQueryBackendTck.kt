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

package me.ahoo.wow.consumer

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.store.QueryIndexNames
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.query.tck.QueryBackendSpec
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The query contract over Acme's snapshots: the in-memory reference backend read through the schema Acme's own
 * adapter, written on the public vocabulary alone, compiles to; and its indexes over the plan the host makes of an
 * aggregate's declarations ([indexPlan]).
 */
class AcmeQueryBackendTck : QueryBackendSpec() {
    // The in-memory reference behind Acme's adapter, matching the reference rounding table.
    override val matrixColumn: String = "memory"

    private val storage = InMemoryQueryStorage()
    private val snapshots = AcmeSnapshotStore(storage)
    private val queries = checkNotNull(AcmeQueries(storage).snapshots(StoreQueryOptions.DEFAULT))

    override suspend fun store(snapshots: List<SnapshotRecord>) {
        snapshots.forEach { this.snapshots.save(it) }
    }

    override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> = checkNotNull(queries.binding(type))

    @Test
    fun `a declared index should be created once and kept`(): Unit = runBlocking {
        val indexes = checkNotNull(queries.indexes)
        indexes.prepare(type)
        val status = indexPlan("ix_status" to listOf("state.status"))
        val name = indexes.inspect(type, status).missing.single()
        name.assert().startsWith("ix_status" + QueryIndexNames.MARK)
        indexes.manage(type, status).created.assert().containsExactly(name)
        indexes.manage(type, status).assert().isEqualTo(QueryIndexReport.NONE)
        indexes.dropUnplanned(type, status).assert().isEmpty()
        // Another definition is another index; the one it replaces goes only once it is there.
        val replaced = indexPlan("ix_status" to listOf("state.status", "state.amount"))
        indexes.dropUnplanned(type, replaced).assert().isEmpty()
        val built = indexes.manage(type, replaced)
        built.unplanned.assert().containsExactly(name)
        indexes.dropUnplanned(type, replaced).assert().containsExactly(name)
        indexes.inspect(type, replaced).assert().isEqualTo(QueryIndexReport.NONE)
    }

    @Test
    fun `validate and none should build, drop and answer as the ddl says`(): Unit = runBlocking {
        val status = indexPlan("ix_status" to listOf("state.status"))
        val validating = checkNotNull(AcmeQueries(storage).snapshots(StoreQueryOptions.of(Ddl.VALIDATE))?.indexes)
        val name = validating.manage(type, status).missing.single()
        validating.inspect(type, status).missing.assert().containsExactly(name)
        validating.dropUnplanned(type, status).assert().isEmpty()
        val none = checkNotNull(AcmeQueries(storage).snapshots(StoreQueryOptions.of(Ddl.NONE))?.indexes)
        none.manage(type, status).assert().isEqualTo(QueryIndexReport.NONE)
        none.inspect(type, status).assert().isEqualTo(QueryIndexReport.NONE)
    }

    @Test
    fun `an index over many values should be refused by Acme, an unknown key by the plan`(): Unit = runBlocking {
        val indexes = checkNotNull(queries.indexes)
        val keywords = indexPlan("ix_keywords" to listOf("state.keywords"))
        assertThrows<IllegalArgumentException> { indexes.manage(type, keywords) }
        assertThrows<IllegalArgumentException> { indexPlan("ix_none" to listOf("state.none")) }
    }
}
