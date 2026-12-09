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

package me.ahoo.wow.migrate

import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.postgresql.ds.PGSimpleDataSource
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * The tool's tables in a target are recorded in `wow_format` as the stores' are, and read strictly (#8548): a fresh
 * target records both at format 1, one that holds either without its record is refused, and a checkpoint a newer tool
 * wrote is not rewritten without what this one does not know.
 */
class TargetCheckpointFormatTest {
    private fun postgres(): DataSource {
        val postgres = WowContainers.postgres
        val database = "wow_migrate_format_${databases.incrementAndGet()}_${System.nanoTime()}"
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use {
            it.createStatement().use { statement -> statement.execute("CREATE DATABASE $database") }
        }
        return PGSimpleDataSource().apply {
            setURL(postgres.jdbcUrl.replace("/${postgres.databaseName}", "/$database"))
            user = postgres.username
            password = postgres.password
        }
    }

    private fun DataSource.execute(sql: String) = connection.use { it.createStatement().use { s -> s.execute(sql) } }

    private fun DataSource.formats(): Map<String, Int> = connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT structure, version FROM wow_format").use { rows ->
                buildMap { while (rows.next()) put(rows.getString(1), rows.getInt(2)) }
            }
        }
    }

    @Test
    fun `a PostgreSQL target records the tool's two tables in wow_format, and refuses one without its record`() {
        val fresh = postgres()
        PostgresCheckpointTable(fresh).createSchema()
        fresh.formats().assert()
            .isEqualTo(mapOf("wow_migrate_checkpoint" to 1, "wow_migrate_imported_key" to 1))
        // Created again: the records stand.
        PostgresCheckpointTable(fresh).createSchema()

        val unrecorded = postgres()
        unrecorded.execute("CREATE TABLE wow_migrate_checkpoint (name text PRIMARY KEY)")
        assertThrows<IllegalStateException> { PostgresCheckpointTable(unrecorded).createSchema() }
            .message!!.assert().startsWith("wow_migrate_checkpoint exists without a format record")
            .contains("Drop it")
    }

    @Test
    fun `a PostgreSQL target's checkpoints holding a section this version does not know refuse the load`() {
        val dataSource = postgres()
        val table = PostgresCheckpointTable(dataSource).also { it.createSchema() }
        table.write("order-service", 0, ImportCheckpoints(), emptyMap()).assert().isTrue()
        dataSource.execute(
            "UPDATE wow_migrate_checkpoint SET checkpoints = checkpoints || '{\"replays\": {}}'::jsonb",
        )
        assertThrows<MigrationException> { table.load("order-service") }.message!!.assert()
            .contains("The checkpoints of migration order-service in wow_migrate_checkpoint holds \"replays\"")
    }

    @Test
    fun `a MongoDB target records the tool's two collections in wow_format, and refuses one without its record`() {
        val fresh = "wow_migrate_format_${databases.incrementAndGet()}"
        MongoCheckpointTable(NineXMongoStore.client, fresh).createSchema()
        NineXMongoStore.client.getDatabase(fresh).getCollection("wow_format").find().toList()
            .associate { it.getString("_id") to it.getInteger("version") }.assert()
            .isEqualTo(mapOf("wow_migrate_checkpoint" to 1, "wow_migrate_imported_key" to 1))
        MongoCheckpointTable(NineXMongoStore.client, fresh).createSchema()

        val unrecorded = "wow_migrate_format_${databases.incrementAndGet()}"
        NineXMongoStore.client.getDatabase(unrecorded).getCollection("wow_migrate_checkpoint")
            .insertOne(Document("_id", "order-service"))
        assertThrows<IllegalStateException> { MongoCheckpointTable(NineXMongoStore.client, unrecorded).createSchema() }
            .message!!.assert().startsWith("wow_migrate_checkpoint exists without a format record")
            .contains("Drop it")
    }

    @Test
    fun `a PostgreSQL target refuses wow_migrate_imported_key when its sequence default is dropped`() {
        val dataSource = postgres()
        PostgresCheckpointTable(dataSource).createSchema()
        dataSource.execute("ALTER TABLE ${PostgresCheckpointTable.KEYS_TABLE} ALTER COLUMN sequence DROP DEFAULT")

        assertThrows<IllegalStateException> { PostgresCheckpointTable(dataSource).createSchema() }.message!!.assert()
            .contains(
                "${PostgresCheckpointTable.KEYS_TABLE}.sequence is bigint NOT NULL",
                "nextval('${PostgresCheckpointTable.KEYS_TABLE}_sequence_seq'::regclass)",
            )
    }

    @Test
    fun `a MongoDB target validates wow_migrate_imported_key_by_name by its keys and options, not its name alone`() {
        val databaseName = "wow_migrate_index_${databases.incrementAndGet()}"
        MongoCheckpointTable(NineXMongoStore.client, databaseName, ddl = Ddl.AUTO).createSchema()
        MongoCheckpointTable(NineXMongoStore.client, databaseName, ddl = Ddl.VALIDATE).createSchema()

        val keys = NineXMongoStore.client.getDatabase(databaseName).getCollection(MongoCheckpointTable.KEYS)
        keys.dropIndex("wow_migrate_imported_key_by_name")

        assertThrows<IllegalStateException> {
            MongoCheckpointTable(NineXMongoStore.client, databaseName, ddl = Ddl.VALIDATE).createSchema()
        }.message!!.assert().contains("wow_migrate_imported_key_by_name", "does not exist")

        // Wrong key specification under the expected name.
        keys.createIndex(
            Indexes.ascending("checkpoint", "prepare_key"),
            IndexOptions().name("wow_migrate_imported_key_by_name"),
        )
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            assertThrows<IllegalStateException> {
                MongoCheckpointTable(NineXMongoStore.client, databaseName, ddl = ddl).createSchema()
            }.message!!.assert().contains("wow_migrate_imported_key_by_name", "its key is")
        }

        // Right keys but wrong uniqueness option.
        keys.dropIndex("wow_migrate_imported_key_by_name")
        keys.createIndex(
            Indexes.ascending("checkpoint", "prepare_key", "_id"),
            IndexOptions().name("wow_migrate_imported_key_by_name").unique(true),
        )
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            assertThrows<IllegalStateException> {
                MongoCheckpointTable(NineXMongoStore.client, databaseName, ddl = ddl).createSchema()
            }.message!!.assert().contains("wow_migrate_imported_key_by_name", "it is unique, and Wow's is not")
        }

        // Right keys under another name.
        keys.dropIndex("wow_migrate_imported_key_by_name")
        keys.createIndex(
            Indexes.ascending("checkpoint", "prepare_key", "_id"),
            IndexOptions().name("other_name"),
        )
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            assertThrows<IllegalStateException> {
                MongoCheckpointTable(NineXMongoStore.client, databaseName, ddl = ddl).createSchema()
            }.message!!.assert().contains("wow_migrate_imported_key_by_name", "other_name")
        }

        // Exact definition passes validate.
        keys.dropIndex("other_name")
        keys.createIndex(
            Indexes.ascending("checkpoint", "prepare_key", "_id"),
            IndexOptions().name("wow_migrate_imported_key_by_name"),
        )
        MongoCheckpointTable(NineXMongoStore.client, databaseName, ddl = Ddl.VALIDATE).createSchema()
    }

    private companion object {
        val databases = AtomicInteger()
    }
}
