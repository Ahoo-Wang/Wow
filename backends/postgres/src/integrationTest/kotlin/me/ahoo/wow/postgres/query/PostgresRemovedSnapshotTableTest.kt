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

package me.ahoo.wow.postgres.query

import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.query.tck.RemovedSnapshotTableSpec
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import javax.sql.DataSource

/** What the snapshot queries of a PostgreSQL store answer once a snapshot table is dropped. */
class PostgresRemovedSnapshotTableTest : RemovedSnapshotTableSpec() {
    private val unused = mutableListOf<HikariDataSource>()

    @AfterEach
    fun close() = unused.forEach(HikariDataSource::close)

    override fun open(ddl: Ddl): Store = open(ddl, PostgresFixture.dataSource)

    override fun openUnused(): Store = open(Ddl.NONE, PostgresFixture.isolated("unused").also { unused += it })

    private fun open(ddl: Ddl, dataSource: DataSource): Store =
        PostgresStore(StoreConfig.of("removed", PostgresStoreProvider.TYPE, ddl = ddl), dataSource)

    override suspend fun remove(type: AggregateType) {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("DROP TABLE ${tables(type).snapshot}") }
        }
    }

    override suspend fun record(type: AggregateType): String? = PostgresFixture.dataSource.connection.use { connection ->
        val record = "SELECT to_jsonb(recorded)::text FROM ${PostgresSnapshotTables.TABLES} AS recorded WHERE structure = ?"
        connection.prepareStatement(record).use { query ->
            query.setString(1, tables(type).base)
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
    }

    private fun tables(type: AggregateType) = PostgresSnapshotTables(type.context, type.name)

    @Test
    fun `under none a write of a removed table should fail as before, a query having refused it`(): Unit = runBlocking {
        store(orders())
        val node = open(Ddl.NONE)
        remove(type)
        val queries = queriesOf(node)
        runCatching { queries.list(ListQuery()) }.isFailure.assert().isTrue()
        // Not skipped as a removed table's is where the store manages it: nothing was concluded for the writes.
        val written = runCatching { node.snapshots(type.context).save(orders().first()) }
        check(written.isFailure) { "The write of a removed table was answered: $written." }
    }
}
