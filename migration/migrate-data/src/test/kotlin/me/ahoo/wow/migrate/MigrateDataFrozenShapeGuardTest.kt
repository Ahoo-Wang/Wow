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
import com.mongodb.MongoNamespace
import com.mongodb.client.ClientSession
import com.mongodb.client.FindIterable
import com.mongodb.client.ListCollectionNamesIterable
import com.mongodb.client.ListIndexesIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.TransactionBody
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.result.InsertManyResult
import com.mongodb.client.result.InsertOneResult
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.MongoIndexDefinition
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import org.bson.Document
import org.bson.conversions.Bson
import org.bson.json.JsonMode
import org.bson.json.JsonWriterSettings
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.JsonNode
import java.nio.file.Path
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement
import javax.sql.DataSource
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Golden fail-on-change guard for `migrate-data`'s frozen storage shapes (#8631):
 * - PostgreSQL's two checkpoint tables (`wow_migrate_checkpoint`, `wow_migrate_imported_key`) and index DDL.
 * - MongoDB's two checkpoint collections, index specification (`wow_migrate_imported_key_by_name`), and written BSON
 *   documents.
 * - The checkpoint JSON file as written by [FileCheckpointRepository].
 *
 * Run with `-Dwow-test.snapshot.update=true` to intentionally rewrite the golden files after a deliberate format change.
 */
class MigrateDataFrozenShapeGuardTest {
    @Test
    fun `migrate-data PostgreSQL checkpoint and imported-key DDL should match the frozen golden schema`() {
        val executed = mutableListOf<String>()
        val statement = mockk<Statement>(relaxed = true) {
            answersSession()
            every { execute(any<String>()) } answers {
                val sql = firstArg<String>()
                if (sql.startsWith("CREATE TABLE") || sql.startsWith("CREATE INDEX")) {
                    executed += sql.trim()
                }
                false
            }
        }
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { createStatement() } returns statement
            every { prepareStatement(any<String>()) } answers {
                val sql = firstArg<String>()
                mockk<PreparedStatement>(relaxed = true) {
                    every { executeQuery() } answers {
                        when {
                            "pg_try_advisory_lock" in sql -> singleBooleanResultSet(true)
                            sql.startsWith("SELECT version FROM wow_format") -> singleIntResultSet(1)
                            "pg_class" in sql -> emptyResultSet()
                            "pg_index" in sql -> emptyResultSet()
                            else -> emptyResultSet()
                        }
                    }
                }
            }
        }
        val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
        // Capture DDL statements before post-creation validation queries pg_temp/catalogs.
        runCatching { PostgresCheckpointTable(dataSource).createSchema() }

        val ddlStatements = executed.filterNot { it.startsWith("CREATE TABLE IF NOT EXISTS wow_format") }
        ddlStatements.assert().hasSize(3)
        val rendered = ddlStatements.joinToString(";\n\n", postfix = ";\n")
        assertGolden(rendered, GOLDEN_DIR.resolve("migrate-data-postgres-ddl.sql"))
    }

    @Test
    fun `migrate-data MongoDB checkpoint collections, index, and written documents should match the frozen golden shapes`() {
        val recording = MongoCheckpointRecording()
        val table = MongoCheckpointTable(
            client = recording.client,
            databaseName = "wow_migrate",
            clock = { 1_760_950_800_000L },
            ddl = Ddl.AUTO,
        )
        table.createSchema()
        table.write(
            name = "shop-mig",
            version = 0L,
            checkpoints = sampleCheckpoints(),
            fences = linkedMapOf("import" to 2L, "compare" to 1L),
        )
        table.addKeys(
            name = "shop-mig",
            keys = listOf(
                ImportedKey(
                    name = "order_no",
                    tenantId = "t1",
                    key = "ORD-2026-001",
                    context = "shop",
                    aggregate = "order",
                    namespace = "order-no",
                    ownerTenantId = "t1",
                    ownerId = "ord-1",
                ),
            ),
            admit = {},
        )

        val payload = linkedMapOf<String, Any?>(
            "collections" to linkedMapOf(
                "checkpoints" to MongoCheckpointTable.CHECKPOINTS,
                "imported_keys" to MongoCheckpointTable.KEYS,
                "format" to MongoCheckpointTable.FORMAT,
                "created_explicitly" to recording.createdCollections,
            ),
            "indexes" to recording.createdIndexes,
            "checkpoint_document" to extendedJson(checkNotNull(recording.checkpointDoc)),
            "imported_key_documents" to checkNotNull(recording.importedKeyDocs).map(::extendedJson),
        )
        val rendered = WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload) + "\n"
        assertGolden(rendered, GOLDEN_DIR.resolve("migrate-data-mongo.json"))
    }

    private inner class MongoCheckpointRecording {
        val createdCollections = mutableListOf<String>()
        val createdIndexes = linkedMapOf<String, MutableList<JsonNode>>()
        var checkpointDoc: Document? = null
        var importedKeyDocs: List<Document>? = null
        private val formats = HashMap<String, Document>()
        private val existing = HashSet<String>()

        val client: MongoClient = buildClient()

        private fun buildClient(): MongoClient {
            val database = mockk<MongoDatabase>(relaxed = true) {
                every { name } returns "wow_migrate"
                every { withWriteConcern(any()) } returns this
                every { withReadConcern(any()) } returns this
                every { withReadPreference(any()) } returns this
                every { withTimeout(any(), any()) } returns this
                every { withCodecRegistry(any()) } returns this
                every { listCollectionNames() } answers { filterableCollectionNames(existing.toList()) }
                every { createCollection(any<String>()) } answers {
                    val name = firstArg<String>()
                    existing += name
                    createdCollections += name
                }
                every { getCollection(MongoCheckpointTable.CHECKPOINTS) } returns checkpointCollection()
                every { getCollection(MongoCheckpointTable.KEYS) } returns keysCollection()
                every { getCollection("wow_format") } returns formatCollection()
            }
            val session = mockk<ClientSession>(relaxed = true) {
                every { withTransaction<Unit>(any<TransactionBody<Unit>>()) } answers {
                    firstArg<TransactionBody<Unit>>().execute()
                }
            }
            return mockk(relaxed = true) {
                every { getDatabase("wow_migrate") } returns database
                every { startSession(any<ClientSessionOptions>()) } returns session
            }
        }

        private fun checkpointCollection(): MongoCollection<Document> = mockk(relaxed = true) {
            every { namespace } returns MongoNamespace("wow_migrate", MongoCheckpointTable.CHECKPOINTS)
            every { find(any<Bson>()) } returns findIterableOf(emptyList())
            every { find(any<ClientSession>(), any<Bson>()) } returns findIterableOf(emptyList())
            every { insertOne(any<Document>()) } answers {
                checkpointDoc = firstArg()
                mockk<InsertOneResult>(relaxed = true)
            }
        }

        private fun keysCollection(): MongoCollection<Document> {
            val indexes = ArrayList<Document>()
            return mockk(relaxed = true) {
                every { namespace } returns MongoNamespace("wow_migrate", MongoCheckpointTable.KEYS)
                every { withWriteConcern(any()) } returns this
                every { withReadConcern(any()) } returns this
                every { withTimeout(any(), any()) } returns this
                every { listIndexes() } answers { listIndexesOf(indexes.toList()) }
                every { createIndex(any<Bson>(), any<IndexOptions>()) } answers {
                    val def = MongoIndexDefinition(firstArg(), secondArg())
                    createdIndexes.getOrPut(MongoCheckpointTable.KEYS) { mutableListOf() }
                        .add(WowJson.mapper.readTree(def.specification))
                    indexes += Document.parse(def.specification)
                    def.name
                }
                every { insertMany(any<ClientSession>(), any<List<Document>>()) } answers {
                    importedKeyDocs = secondArg()
                    mockk<InsertManyResult>(relaxed = true)
                }
            }
        }

        private fun formatCollection(): MongoCollection<Document> = mockk(relaxed = true) {
            every { withWriteConcern(any()) } returns this
            every { withReadConcern(any()) } returns this
            every { withTimeout(any(), any()) } returns this
            every { insertOne(any<Document>()) } answers {
                val doc = firstArg<Document>()
                existing += "wow_format"
                formats[doc.getString("_id")] = doc
                mockk<InsertOneResult>(relaxed = true)
            }
            every { find(any<Bson>()) } answers {
                val id = firstArg<Bson>().toBsonDocument().getString("_id", null)?.value
                findIterableOf(listOfNotNull(id?.let(formats::get)))
            }
        }

        private fun filterableCollectionNames(snapshot: List<String>): ListCollectionNamesIterable {
            var filtered: String? = null
            return mockk(relaxed = true) {
                every { filter(any<Bson>()) } answers {
                    filtered = firstArg<Bson>().toBsonDocument().getString("name", null)?.value
                    this@mockk
                }
                every { first() } answers {
                    val f = filtered
                    if (f == null) snapshot.firstOrNull() else snapshot.firstOrNull { it == f }
                }
                every { iterator() } answers {
                    val f = filtered
                    cursorOf(if (f == null) snapshot else snapshot.filter { it == f })
                }
                every { spliterator() } answers { snapshot.spliterator() }
            }
        }
    }

    @Test
    fun `migrate-data checkpoint file as written by FileCheckpointRepository should match the frozen golden JSON`(
        @TempDir dir: Path,
    ) {
        val file = dir.resolve("checkpoints.json")
        runBlocking {
            FileCheckpointRepository(file).save(sampleCheckpoints())
        }
        val written = file.readText()
        // Normalize line endings and ensure trailing newline for cross-platform golden comparison.
        val normalized = written.replace("\r\n", "\n").trimEnd('\n') + "\n"
        assertGolden(normalized, GOLDEN_DIR.resolve("migrate-data-checkpoint.json"))
    }

    private fun sampleCheckpoints(): ImportCheckpoints = ImportCheckpoints(
        format = ImportCheckpoints.FORMAT,
        aggregates = linkedMapOf("shop.order" to sampleAggregateCheckpoint()),
        compared = linkedMapOf("shop.order" to sampleCompareCheckpoint()),
        snapshots = linkedMapOf("shop.order" to sampleSnapshotCheckpoint()),
        reservations = linkedMapOf(
            "order_no" to ReservationCheckpoint(
                after = "ORD-050",
                completed = false,
                imported = 40L,
                already = 5L,
                pending = 2L,
                expired = 1L,
                unresolved = 1L,
                released = 1L,
                // #9851: the page size the walk started with.
                pageSize = 500,
            ),
        ),
        compensation = CompensationCheckpoint(
            after = "exec-050",
            completed = false,
            imported = 10L,
            already = 2L,
            unresolved = 1L,
            others = 0L,
            resolved = 3L,
            restated = 1L,
        ),
        exports = linkedMapOf(
            "shop" to ExportCheckpoint(
                partitions = linkedMapOf(0 to 15L, 1 to 22L),
                exported = 35L,
                already = 2L,
            ),
        ),
        coverage = linkedMapOf("shop.order" to CoverageCheckpoint(checkedTo = 1_760_950_500_000L)),
        // #9850: the stores the checkpoints were made against.
        stores = StoreIdentities(
            source = mapOf(
                "execution_failed_snapshot" to "5b7e0c1a9d2f4e3b8a6c1d0e9f8a7b6c",
                "order_event_stream" to "0f1e2d3c4b5a69788796a5b4c3d2e1f0",
            ),
            target = "7d1e-target-id",
        ),
    )

    private fun sampleAggregateCheckpoint(): AggregateCheckpoint = AggregateCheckpoint(
        startedAt = 1_760_950_000_000L,
        completed = false,
        tailedTo = 1_760_950_500_000L,
        tailedAt = 1_760_950_600_000L,
        ranges = listOf(
            RangeCheckpoint(
                from = "ord-000",
                until = "ord-999",
                after = NineXAggregateId(id = "ord-100", tenantId = "t1"),
                completed = false,
            ),
        ),
    )

    private fun sampleCompareCheckpoint(): CompareCheckpoint = CompareCheckpoint(
        since = ComparisonStart(heads = linkedMapOf(0 to 10L, 1 to 20L), at = 1_760_950_700_000L, fingerprint = "fp-1"),
        sample = 100,
        after = NineXAggregateId(id = "ord-050", tenantId = "t1"),
        completed = false,
        snapshots = 50L,
        compared = 49L,
        differing = 1L,
        kinds = linkedMapOf("state" to 1L),
        differs = linkedMapOf("t1/ord-042" to listOf("state")),
        failed = 1L,
        failedInstances = listOf("t1/ord-049"),
        again = AgainCheckpoint(
            start = ComparisonStart(heads = linkedMapOf(0 to 12L), at = 1_760_950_750_000L, fingerprint = "fp-1"),
            after = "t1/ord-010",
            recompared = 5L,
            differs = linkedMapOf("t1/ord-042" to listOf("state")),
            failed = listOf("t1/ord-049"),
        ),
    )

    private fun sampleSnapshotCheckpoint(): SnapshotCheckpoint = SnapshotCheckpoint(
        heads = linkedMapOf(0 to 10L, 1 to 20L),
        after = NineXAggregateId(id = "ord-050", tenantId = "t1"),
        completed = false,
        written = 48L,
        skipped = 1L,
        failed = 1L,
        failedInstances = listOf(NineXAggregateId(id = "ord-049", tenantId = "t1")),
        // #11482: the snapshot fingerprint (manifests, classpath, time zone, tool) under which snapshots were written.
        fingerprint = "fp-1",
    )

    private fun emptyResultSet(): ResultSet = mockk(relaxed = true) { every { next() } returns false }

    private fun singleBooleanResultSet(value: Boolean): ResultSet = mockk(relaxed = true) {
        var read = false
        every { next() } answers { !read.also { read = true } }
        every { getBoolean(1) } returns value
    }

    private fun singleIntResultSet(value: Int): ResultSet = mockk(relaxed = true) {
        var read = false
        every { next() } answers { !read.also { read = true } }
        every { getInt(1) } returns value
    }

    private fun listIndexesOf(docs: List<Document>): ListIndexesIterable<Document> = mockk(relaxed = true) {
        every { into(any<MutableCollection<Document>>()) } answers {
            firstArg<MutableCollection<Document>>().apply { addAll(docs) }
        }
        every { iterator() } answers { cursorOf(docs) }
        every { spliterator() } answers { docs.spliterator() }
    }

    private fun findIterableOf(docs: List<Document>): FindIterable<Document> = mockk(relaxed = true) {
        every { filter(any()) } returns this
        every { projection(any()) } returns this
        every { first() } answers { docs.firstOrNull() }
        every { iterator() } answers { cursorOf(docs) }
    }

    private fun <T : Any> cursorOf(items: List<T>): MongoCursor<T> {
        val iterator = items.iterator()
        return mockk(relaxed = true) {
            every { hasNext() } answers { iterator.hasNext() }
            every { next() } answers { iterator.next() }
        }
    }

    private fun extendedJson(bson: Bson): JsonNode =
        WowJson.mapper.readTree(bson.toBsonDocument().toJson(EXTENDED_JSON))

    private fun assertGolden(actual: String, file: Path) {
        if (UPDATE) {
            file.parent.createDirectories()
            file.writeText(actual)
            return
        }
        if (!file.exists()) {
            throw AssertionError("Missing golden file $file: run with -D$UPDATE_PROP=true to write it.")
        }
        actual.assert().describedAs("Frozen migrate-data guard $file (rewrite with -D$UPDATE_PROP=true)")
            .isEqualTo(file.readText())
    }

    private companion object {
        val EXTENDED_JSON: JsonWriterSettings = JsonWriterSettings.builder().outputMode(JsonMode.EXTENDED).build()
        const val UPDATE_PROP = "wow-test.snapshot.update"
        val UPDATE = System.getProperty(UPDATE_PROP).equals("true", ignoreCase = true)
        val GOLDEN_DIR: Path = Path.of("src/test/resources/frozen")
    }
}
