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

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.error.QueryStorageUnavailableException
import me.ahoo.wow.query.tck.RemovedSnapshotTableSpec
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/** What the snapshot queries of a PostgreSQL store answer once a snapshot table is dropped. */
class PostgresRemovedSnapshotTableTest : RemovedSnapshotTableSpec() {
    private val opened = mutableListOf<HikariDataSource>()

    @AfterEach
    fun close() = opened.forEach(HikariDataSource::close)

    override fun open(ddl: Ddl): Store = open(ddl, PostgresFixture.dataSource)

    override fun openUnused(): Store = open(Ddl.NONE, isolated("unused"))

    private fun open(ddl: Ddl, dataSource: DataSource): Store =
        PostgresStore(StoreConfig.of("removed", PostgresStoreProvider.TYPE, ddl = ddl), dataSource)

    private fun isolated(prefix: String, behind: String? = null): DataSource =
        PostgresFixture.isolated(prefix, behind).also { opened += it }

    override suspend fun structures(unused: Store): List<String> = structures((unused as PostgresStore).dataSource)

    /** The relations of the first schema [dataSource] looks in, whatever their kind. */
    private fun structures(dataSource: DataSource): List<String> = dataSource.connection.use { connection ->
        val relations = "SELECT c.relname FROM pg_class c WHERE c.relnamespace = current_schema()::regnamespace"
        connection.prepareStatement(relations).use { query ->
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    override suspend fun recordLater(unused: Store) = recordLater((unused as PostgresStore).dataSource)

    /** Makes the registry in the first schema [dataSource] looks in, and records it a format ahead. */
    private fun recordLater(dataSource: DataSource) = dataSource.connection.use { connection ->
        PostgresSnapshotTables(type.context, type.name).registry(connection, Ddl.AUTO)
        val later = "UPDATE ${PostgresFormat.TABLE} SET version = version + 1 WHERE structure = ?"
        connection.prepareStatement(later).use { update ->
            update.setString(1, PostgresSnapshotTables.TABLES)
            check(update.executeUpdate() == 1) { "${PostgresSnapshotTables.TABLES} has no recorded format." }
        }
    }

    override suspend fun remove(type: AggregateType) =
        execute(PostgresFixture.dataSource, "DROP TABLE ${tables(type).snapshot}")

    private fun execute(dataSource: DataSource, vararg statements: String) = dataSource.connection.use { connection ->
        connection.createStatement().use { statement -> statements.forEach(statement::execute) }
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

    /**
     * A store under `ddl: none` whose own schema comes first in the search path and holds nothing, before the schema
     * another store made and recorded [type]'s table in, with [orders].
     */
    private suspend fun behind(): Pair<PostgresStore, DataSource> {
        val made = isolated("made")
        val snapshots = open(Ddl.AUTO, made).snapshots(type.context)
        snapshots.rebuilds.prepare(type)
        snapshots.rebuilds.replace(type, null, SnapshotTable.of(1, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
        orders().forEach { snapshots.save(it).written.assert().isTrue() }
        val schema = made.connection.use { it.schema }
        return open(Ddl.NONE, isolated("first", behind = schema)) as PostgresStore to made
    }

    @Test
    fun `under none a query of a table removed from a later schema of the search path should be refused`() {
        runBlocking {
            val (node, made) = behind()
            val queries = queriesOf(node)
            // The queries do read the later schema: the first one holds nothing.
            queries.list(ListQuery()).assert().hasSize(orders().size)
            structures(node.dataSource).assert().isEmpty()
            execute(made, "DROP TABLE ${tables(type).snapshot}")
            refused(queries, "dropped from the later schema")
            structures(node.dataSource).assert().isEmpty()
        }
    }

    @Test
    fun `under none a registry of a later format should be refused in a later schema of the search path too`() {
        runBlocking {
            val (node, made) = behind()
            val queries = queriesOf(node)
            recordLater(made)
            execute(made, "DROP TABLE ${tables(type).snapshot}")
            laterFormat(queries, "a later format in the later schema")
        }
    }

    @Test
    fun `a table put back under a record that says removed should be read as removed until it is renewed`() {
        runBlocking {
            store(orders())
            val rebuilds = open(Ddl.AUTO).snapshots(type.context).rebuilds
            missingUnder().assert().isFalse()
            remove(type)
            // A node that manages its tables finds it, and records it; then an operator puts an empty one back.
            val removedRecord = checkNotNull(rebuilds.table(type))
            removedRecord.removed.assert().isTrue()
            execute(PostgresFixture.dataSource, *tables(type).ddl().toTypedArray())
            missingUnder().assert().isTrue()
            rebuilds.prepare(type)
            rebuilds.replace(type, removedRecord, removedRecord.renewed(2)).assert().isTrue()
            checkNotNull(rebuilds.table(type)).removed.assert().isFalse()
            missingUnder().assert().isFalse()
        }
    }

    private fun missingUnder(): Boolean = PostgresFixture.dataSource.connection.use(tables(type)::missingUnder)

    @Test
    fun `under none a query that missed its table should fail while the record cannot be read, not answer empty`() {
        runBlocking {
            store(orders())
            var down = false
            val own = object : DataSource by PostgresFixture.dataSource {
                override fun getConnection(): Connection {
                    if (down) throw SQLException("The database is down.", "08006")
                    return PostgresFixture.dataSource.connection
                }
            }
            // The queries read another DataSource, which does not have the table and stays up.
            val config = StoreConfig.of("removed", PostgresStoreProvider.TYPE, ddl = Ddl.NONE)
            val queries = queriesOf(PostgresStore(config, own, isolated("reads")))
            remove(type)
            refused(queries, "read again")
            down = true
            failed(queries, "its record not read") { failure, query ->
                failure.assert().describedAs(query).isInstanceOf(QueryStorageUnavailableException::class.java)
            }
            down = false
            refused(queries, "read again")
        }
    }

    @Test
    fun `under none the refusal should be logged once, naming the table to make before the generation`() {
        runBlocking {
            store(orders())
            val queries = queriesOf(open(Ddl.NONE))
            remove(type)
            val logged = refusalsOf(type) { refused(queries, "removed") }.single()
            logged.assert().contains("[removed]", "ddl is none", "create the table ${tables(type).snapshot}")
        }
    }

    /** What the refusals of [type]'s queries log while [block] runs: other tests' run beside them. */
    private suspend fun refusalsOf(type: AggregateType, block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(QueryDatasetUnavailableException::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.map { it.formattedMessage }.filter { "[$type]" in it }
    }
}
