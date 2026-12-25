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

import com.mongodb.ClientSessionOptions
import com.mongodb.ErrorCategory
import com.mongodb.MongoCommandException
import com.mongodb.MongoWriteException
import com.mongodb.ReadConcern
import com.mongodb.ReadPreference
import com.mongodb.TransactionOptions
import com.mongodb.WriteConcern
import com.mongodb.client.ClientSession
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.Sorts
import com.mongodb.client.model.Updates
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoIndexDefinition
import me.ahoo.wow.mongo.MongoTimeouts
import me.ahoo.wow.postgres.PostgresConnections
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import org.bson.Document
import org.bson.types.ObjectId
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * The [CheckpointTable] on a PostgreSQL target, in its database beside the log: `wow_migrate_checkpoint`, one row per
 * migration, its checkpoints the JSON the checkpoint file holds; and `wow_migrate_imported_key`, one row per key, in
 * the order recorded (`sequence`). A key write reads the fences in the same transaction, `FOR SHARE`, so a write of
 * the checkpoints waits for it, and it for one in progress.
 *
 * Both tables are recorded in `wow_format` at [FORMAT], as the stores' are ([PostgresFormat]): the tool creates them
 * whatever the target's `ddl`, and refuses a table that exists without its record. Their text keys (`name`,
 * `checkpoint`, `prepare_key`) compare by code point (`COLLATE "C"`), as every text key of the stores does.
 */
internal class PostgresCheckpointTable(
    private val dataSource: DataSource,
    private val clock: () -> Long = System::currentTimeMillis,
) : CheckpointTable {
    /**
     * Creates the tables when missing, each recorded at [FORMAT], as the stores create theirs ([PostgresFormat.schema]):
     * under the lock every creation of the database takes, then checked with their keys and index.
     */
    fun createSchema() {
        PostgresConnections.use(dataSource) { connection ->
            PostgresFormat.schema(connection, Ddl.AUTO, listOf(CHECKPOINTS to FORMAT, KEYS_TABLE to FORMAT), DDL)
        }
    }

    override fun load(name: String): StoredCheckpoints? = PostgresConnections.use(dataSource) { connection ->
        connection.prepareStatement(LOAD).use { select ->
            select.setString(1, name)
            select.executeQuery().use { row ->
                if (!row.next()) {
                    null
                } else {
                    StoredCheckpoints(
                        ImportCheckpoints.read(
                            row.getString("checkpoints"),
                            "The checkpoints of migration $name in $CHECKPOINTS",
                        ),
                        row.getLong("version"),
                        fencesOf(row.getString("fences")),
                    )
                }
            }
        }
    }

    override fun write(
        name: String,
        version: Long,
        checkpoints: ImportCheckpoints,
        fences: Map<String, Long>,
    ): Boolean = PostgresConnections.use(dataSource) { connection ->
        connection.prepareStatement(if (version == 0L) INSERT else UPDATE).use { write ->
            write.setLong(1, version + 1)
            write.setString(2, WowJson.mapper.writeValueAsString(checkpoints.withoutNul()))
            write.setString(3, WowJson.mapper.writeValueAsString(fences))
            write.setLong(4, clock())
            write.setString(5, name)
            if (version != 0L) {
                write.setLong(6, version)
            }
            write.executeUpdate() == 1
        }
    }

    override fun addKeys(name: String, keys: List<ImportedKey>, admit: (Map<String, Long>) -> Unit) {
        fenced(name, admit) { connection ->
            connection.prepareStatement(INSERT_KEY).use { insert ->
                keys.forEach { key ->
                    insert.setString(1, name)
                    insert.setString(2, key.name)
                    insert.setString(3, WowJson.mapper.writeValueAsString(key))
                    insert.addBatch()
                }
                insert.executeBatch()
            }
        }
    }

    override fun keys(name: String, prepareKey: String, after: String?, limit: Int): List<RecordedKey> =
        PostgresConnections.use(dataSource) { connection ->
            connection.prepareStatement(KEYS).use { select ->
                select.setString(1, name)
                select.setString(2, prepareKey)
                select.setLong(3, after?.toLong() ?: 0)
                select.setInt(4, limit)
                select.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            add(
                                RecordedKey(
                                    rows.getLong("sequence").toString(),
                                    ImportedKey.read(rows.getString("imported_key"), "A key of $KEYS_TABLE"),
                                ),
                            )
                        }
                    }
                }
            }
        }

    override fun removeKeys(name: String, positions: List<String>, admit: (Map<String, Long>) -> Unit) {
        fenced(name, admit) { connection ->
            connection.prepareStatement(REMOVE_KEYS).use { delete ->
                delete.setString(1, name)
                delete.setArray(2, connection.createArrayOf("bigint", positions.map(String::toLong).toTypedArray()))
                delete.executeUpdate()
            }
        }
    }

    /**
     * The target's identity: a row of its own under [CheckpointTable.IDENTITY], version 0, whose `checkpoints` hold
     * only `{"target": "<id>"}`; inserted unless there is one, then read.
     */
    override fun identity(): String = PostgresConnections.use(dataSource) { connection ->
        connection.prepareStatement(INSERT_IDENTITY).use { insert ->
            insert.setString(1, WowJson.mapper.writeValueAsString(mapOf(TARGET to UUID.randomUUID().toString())))
            insert.setLong(2, clock())
            insert.setString(3, CheckpointTable.IDENTITY)
            insert.executeUpdate()
        }
        connection.prepareStatement(IDENTITY).use { select ->
            select.setString(1, CheckpointTable.IDENTITY)
            select.executeQuery().use { row ->
                check(row.next()) { "The target's identity in $CHECKPOINTS was not recorded." }
                row.getString(TARGET)
            }
        }
    }

    override fun removeAllKeys(name: String, admit: (Map<String, Long>) -> Unit) {
        fenced(name, admit) { connection ->
            connection.prepareStatement(REMOVE_ALL_KEYS).use { delete ->
                delete.setString(1, name)
                delete.executeUpdate()
            }
        }
    }

    /** Runs [write] in one transaction with [admit] of the fences, read `FOR SHARE`: none when nothing is written. */
    private fun fenced(name: String, admit: (Map<String, Long>) -> Unit, write: (Connection) -> Unit) {
        transaction { connection ->
            val fences = connection.prepareStatement(FENCES_FOR_SHARE).use { select ->
                select.setString(1, name)
                select.executeQuery().use { row -> if (row.next()) fencesOf(row.getString("fences")) else emptyMap() }
            }
            admit(fences)
            write(connection)
        }
    }

    private fun <T> transaction(block: (Connection) -> T): T = PostgresConnections.use(dataSource) { connection ->
        val autoCommit = connection.autoCommit
        connection.autoCommit = false
        val result = try {
            block(connection).also { connection.commit() }
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            runCatching { connection.rollback() }.exceptionOrNull()?.let(failure::addSuppressed)
            runCatching { connection.autoCommit = autoCommit }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        connection.autoCommit = autoCommit
        result
    }

    companion object {
        const val CHECKPOINTS = "wow_migrate_checkpoint"
        const val KEYS_TABLE = "wow_migrate_imported_key"

        /** The format of both tables, as `wow_format` records it. */
        const val FORMAT: Int = 1

        private val DDL = listOf(
            """
            CREATE TABLE IF NOT EXISTS $CHECKPOINTS (
                name text COLLATE "C" CONSTRAINT "${CHECKPOINTS}__pkey" PRIMARY KEY,
                version bigint NOT NULL,
                checkpoints jsonb NOT NULL,
                fences jsonb NOT NULL,
                updated_at bigint NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS $KEYS_TABLE (
                checkpoint text COLLATE "C" NOT NULL,
                sequence bigserial NOT NULL,
                prepare_key text COLLATE "C" NOT NULL,
                imported_key jsonb NOT NULL,
                CONSTRAINT "${KEYS_TABLE}__pkey" PRIMARY KEY (checkpoint, sequence)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS \"${KEYS_TABLE}__by_name\" ON $KEYS_TABLE (checkpoint, prepare_key, sequence)",
        )
        private const val LOAD = "SELECT version, checkpoints, fences FROM $CHECKPOINTS WHERE name = ?"
        private const val INSERT = "INSERT INTO $CHECKPOINTS (version, checkpoints, fences, updated_at, name) " +
            "VALUES (?, ?::jsonb, ?::jsonb, ?, ?) ON CONFLICT (name) DO NOTHING"
        private const val UPDATE = "UPDATE $CHECKPOINTS SET version = ?, checkpoints = ?::jsonb, fences = ?::jsonb, " +
            "updated_at = ? WHERE name = ? AND version = ?"
        private const val FENCES_FOR_SHARE = "SELECT fences FROM $CHECKPOINTS WHERE name = ? FOR SHARE"
        private const val INSERT_KEY =
            "INSERT INTO $KEYS_TABLE (checkpoint, prepare_key, imported_key) VALUES (?, ?, ?::jsonb)"
        private const val KEYS = "SELECT sequence, imported_key FROM $KEYS_TABLE " +
            "WHERE checkpoint = ? AND prepare_key = ? AND sequence > ? ORDER BY sequence LIMIT ?"
        private const val REMOVE_KEYS = "DELETE FROM $KEYS_TABLE WHERE checkpoint = ? AND sequence = ANY(?)"
        private const val REMOVE_ALL_KEYS = "DELETE FROM $KEYS_TABLE WHERE checkpoint = ?"
        private const val TARGET = "target"
        private const val INSERT_IDENTITY = "INSERT INTO $CHECKPOINTS (version, checkpoints, fences, updated_at, name) " +
            "VALUES (0, ?::jsonb, '{}'::jsonb, ?, ?) ON CONFLICT (name) DO NOTHING"
        private const val IDENTITY = "SELECT checkpoints->>'$TARGET' AS $TARGET FROM $CHECKPOINTS WHERE name = ?"
    }
}

/**
 * The [CheckpointTable] on a MongoDB target, a replica set, in its database beside the log: `wow_migrate_checkpoint`,
 * one document per migration, its checkpoints the JSON the checkpoint file holds; and `wow_migrate_imported_key`, one
 * document per key, in the order recorded (its `_id`). A key write runs in a transaction that reads the fences and
 * writes the checkpoints' document, so a write of the checkpoints at once conflicts with it, and one of them is
 * retried.
 *
 * Its collections follow the target's [ddl], as the stores' do: `auto` creates them, `validate` only checks that both
 * collections and the keys' index exist, and `none` does neither. Both are recorded in `wow_format` at [FORMAT], as
 * the stores' are ([MongoFormat.claim]): a collection that exists without its record is refused.
 *
 * Its database is opened as the stores' are, whatever the client's defaults ([MongoDatabases.of]): majority writes and
 * primary reads. An identity lost on a failover would be recorded anew, and refuse every checkpoint.
 */
internal class MongoCheckpointTable(
    private val client: MongoClient,
    databaseName: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ddl: Ddl = Ddl.AUTO,
) : CheckpointTable {
    private val database = MongoDatabases.of(client, databaseName)
    private val checkpoints: MongoCollection<Document> = database.getCollection(CHECKPOINTS)
    private val keys: MongoCollection<Document> = database.getCollection(KEYS)

    /**
     * Makes sure of the two collections and the keys' index as [ddl] says: creates what is missing, or refuses a
     * target missing any of them or holding the keys' index with another definition, naming what to create or fix.
     */
    fun createSchema() {
        listOf(CHECKPOINTS, KEYS).forEach { MongoFormat.claim(database, it, FORMAT, ddl) }
        when (ddl) {
            Ddl.AUTO -> {
                if (CHECKPOINTS !in database.listCollectionNames()) {
                    createCollection()
                }
                MongoFormat.index(keys, KEYS_INDEX_DEF, ddl)
            }

            Ddl.VALIDATE -> {
                val names = database.listCollectionNames().toSet()
                if (CHECKPOINTS !in names || KEYS !in names) {
                    throw MigrationException(
                        "The target lacks the checkpoint collections, and ddl validate only checks them: create " +
                            "$CHECKPOINTS, and $KEYS with the index $KEYS_INDEX on { $CHECKPOINT: 1, $PREPARE_KEY: 1, " +
                            "$ID: 1 }.",
                    )
                }
                MongoFormat.index(keys, KEYS_INDEX_DEF, ddl)
            }

            Ddl.NONE -> Unit
        }
    }

    /** Creates the checkpoints' collection; another run creating it at once creates it too. */
    private fun createCollection() {
        try {
            database.createCollection(CHECKPOINTS)
        } catch (exists: MongoCommandException) {
            if (exists.errorCode != NAMESPACE_EXISTS) throw exists
        }
    }

    override fun load(name: String): StoredCheckpoints? = checkpoints.find(Filters.eq(ID, name)).first()?.let {
        StoredCheckpoints(
            ImportCheckpoints.read(
                it.getString(CHECKPOINTS_FIELD),
                "The checkpoints of migration $name in $CHECKPOINTS",
            ),
            it.getLong(VERSION),
            fencesOf(it),
        )
    }

    override fun write(
        name: String,
        version: Long,
        checkpoints: ImportCheckpoints,
        fences: Map<String, Long>,
    ): Boolean {
        val document = Document(ID, name)
            .append(VERSION, version + 1)
            .append(CHECKPOINTS_FIELD, WowJson.mapper.writeValueAsString(checkpoints))
            .append(FENCES, Document(fences))
            .append(UPDATED_AT, clock())
        if (version != 0L) {
            return this.checkpoints.replaceOne(Filters.and(Filters.eq(ID, name), Filters.eq(VERSION, version)), document)
                .matchedCount == 1L
        }
        return try {
            this.checkpoints.insertOne(document)
            true
        } catch (duplicate: MongoWriteException) {
            if (duplicate.error.category != ErrorCategory.DUPLICATE_KEY) throw duplicate
            false
        }
    }

    override fun addKeys(name: String, keys: List<ImportedKey>, admit: (Map<String, Long>) -> Unit) {
        fenced(name, admit) { session ->
            this.keys.insertMany(
                session,
                keys.map { key ->
                    Document(CHECKPOINT, name)
                        .append(PREPARE_KEY, key.name)
                        .append(IMPORTED_KEY, WowJson.mapper.writeValueAsString(key))
                },
            )
        }
    }

    override fun keys(name: String, prepareKey: String, after: String?, limit: Int): List<RecordedKey> {
        val filters = listOfNotNull(
            Filters.eq(CHECKPOINT, name),
            Filters.eq(PREPARE_KEY, prepareKey),
            after?.let { Filters.gt(ID, ObjectId(it)) },
        )
        return keys.find(Filters.and(filters)).sort(Sorts.ascending(ID)).limit(limit).map {
            RecordedKey(
                it.getObjectId(ID).toHexString(),
                ImportedKey.read(it.getString(IMPORTED_KEY), "A key of $KEYS"),
            )
        }.toList()
    }

    override fun removeKeys(name: String, positions: List<String>, admit: (Map<String, Long>) -> Unit) {
        fenced(name, admit) { session ->
            keys.deleteMany(
                session,
                Filters.and(Filters.eq(CHECKPOINT, name), Filters.`in`(ID, positions.map(::ObjectId)))
            )
        }
    }

    override fun removeAllKeys(name: String, admit: (Map<String, Long>) -> Unit) {
        fenced(name, admit) { session -> keys.deleteMany(session, Filters.eq(CHECKPOINT, name)) }
    }

    /**
     * The target's identity: a document of its own, `_id` [CheckpointTable.IDENTITY], holding only `target`, the id,
     * and when it was recorded; inserted unless there is one, then read.
     */
    override fun identity(): String {
        if (ddl == Ddl.NONE && CHECKPOINTS !in database.listCollectionNames()) {
            throw MigrationException(
                "$CHECKPOINTS does not exist, and ddl none creates nothing: create it first, with ddl auto once or " +
                    "the migration tool. The target's identity, which the checkpoints record, is kept there.",
            )
        }
        try {
            checkpoints.insertOne(
                Document(ID, CheckpointTable.IDENTITY)
                    .append(TARGET, UUID.randomUUID().toString())
                    .append(UPDATED_AT, clock()),
            )
        } catch (duplicate: MongoWriteException) {
            if (duplicate.error.category != ErrorCategory.DUPLICATE_KEY) throw duplicate
        }
        return checkNotNull(checkpoints.find(Filters.eq(ID, CheckpointTable.IDENTITY)).first()?.getString(TARGET)) {
            "The target's identity in $CHECKPOINTS was not recorded."
        }
    }

    /**
     * Runs [write] in a transaction with [admit] of the fences, which also writes the checkpoints' document (when
     * there is one): a concurrent write of it then conflicts, and the transaction runs again, reading the new fences.
     * All its runs together are bounded by [FENCED]'s timeout.
     */
    private fun fenced(name: String, admit: (Map<String, Long>) -> Unit, write: (ClientSession) -> Unit) {
        client.startSession(FENCED).use { session ->
            session.withTransaction<Unit> {
                val stored = checkpoints.find(session, Filters.eq(ID, name)).first()
                admit(stored?.let(::fencesOf).orEmpty())
                if (stored != null) {
                    checkpoints.updateOne(session, Filters.eq(ID, name), Updates.set(KEYS_AT, clock()))
                }
                write(session)
            }
        }
    }

    private fun fencesOf(document: Document): Map<String, Long> =
        document.get(FENCES, Document::class.java).orEmpty().mapValues { (it.value as Number).toLong() }

    companion object {
        const val CHECKPOINTS = "wow_migrate_checkpoint"
        const val KEYS = "wow_migrate_imported_key"

        /** The format of both collections, as `wow_format` records it. */
        const val FORMAT: Int = 1
        private const val KEYS_INDEX = "wow_migrate_imported_key_by_name"
        private const val NAMESPACE_EXISTS = 48
        private const val ID = "_id"
        private const val VERSION = "version"
        private const val CHECKPOINTS_FIELD = "checkpoints"
        private const val FENCES = "fences"
        private const val UPDATED_AT = "updated_at"
        private const val KEYS_AT = "keys_at"
        private const val CHECKPOINT = "checkpoint"
        private const val PREPARE_KEY = "prepare_key"
        private const val IMPORTED_KEY = "imported_key"
        private const val TARGET = "target"

        /**
         * A transaction takes its settings from its session, not from the collections, and what a session does not name
         * from the client: a read preference or a read concern no transaction may have among them. Without a timeout of
         * its own the driver refuses the calls of the collections, which have one.
         */
        private val FENCED: ClientSessionOptions = ClientSessionOptions.builder().defaultTransactionOptions(
            TransactionOptions.builder()
                .readPreference(ReadPreference.primary())
                .readConcern(ReadConcern.MAJORITY)
                .writeConcern(WriteConcern.MAJORITY)
                .timeout(MongoTimeouts.OPERATION.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                .build(),
        ).build()
        private val KEYS_INDEX_DEF = MongoIndexDefinition(
            Indexes.ascending(CHECKPOINT, PREPARE_KEY, ID),
            IndexOptions().name(KEYS_INDEX),
        )
    }
}

/** The fences of a PostgreSQL row, a JSON object of epochs by role. */
private fun fencesOf(json: String): Map<String, Long> =
    WowJson.mapper.readValue(json, Map::class.java).entries.associate { (role, epoch) ->
        role as String to (epoch as Number).toLong()
    }
