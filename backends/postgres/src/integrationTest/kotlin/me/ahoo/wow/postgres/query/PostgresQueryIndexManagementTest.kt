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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryBindings
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.query.tck.SnapshotQueryIndexManagementSpec
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.facet

/** The index contract against PostgreSQL: each test's fresh context is a fresh snapshot table. */
class PostgresQueryIndexManagementTest : SnapshotQueryIndexManagementSpec() {
    private val table: String get() = PostgresSnapshotTables(type.context, type.name).snapshot

    override suspend fun store(snapshots: List<SnapshotRecord>) {
        val store = PostgresFixture.snapshotStore(type.context)
        snapshots.forEach { store.save(it) }
    }

    override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> =
        checkNotNull(PostgresSnapshotQueryStorage(PostgresFixture.dataSource, type.context).binding(type))

    override fun queries(ddl: Ddl): StoreQueryBindings {
        val store = PostgresStore(
            StoreConfig("indexes", PostgresStoreProvider.TYPE, ddl = ddl),
            PostgresFixture.dataSource,
        )
        return checkNotNull(checkNotNull(store.facet<StoreQueries>()).snapshots(StoreQueryOptions.of(ddl)))
    }

    // A build waits for the long writer: under way, and held there until it ends.
    override fun holdBuild(): AutoCloseable = holdWrites()

    override fun holdWrites(): AutoCloseable {
        val connection = PostgresFixture.dataSource.connection
        connection.autoCommit = false
        connection.createStatement().use { it.execute("LOCK TABLE $table IN ROW EXCLUSIVE MODE") }
        return AutoCloseable {
            connection.use { it.rollback() }
        }
    }

    // What a CREATE INDEX CONCURRENTLY that ended before it finished leaves: the index, not valid.
    override fun interrupt(name: String) {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE pg_index SET indisvalid = false WHERE indexrelid = ?::regclass").use {
                it.setString(1, PostgresQueryIndexes.quoteIdentifier(name))
                it.executeUpdate()
            }
        }
    }

    override fun operatorIndex(): String {
        val name = "ops_" + type.context.replace('-', '_') + "_by_version"
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("CREATE INDEX \"$name\" ON $table (tenant_id, version)") }
        }
        return name
    }

    override fun indexNames(): Set<String> = PostgresFixture.dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT c.relname FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid WHERE i.indrelid = to_regclass(?)",
        ).use { query ->
            query.setString(1, table)
            query.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    override fun identity(name: String): Any = PostgresFixture.dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT ?::regclass::oid").use { query ->
            query.setString(1, PostgresQueryIndexes.quoteIdentifier(name))
            query.executeQuery().use { rows ->
                rows.next()
                rows.getLong(1)
            }
        }
    }
}
