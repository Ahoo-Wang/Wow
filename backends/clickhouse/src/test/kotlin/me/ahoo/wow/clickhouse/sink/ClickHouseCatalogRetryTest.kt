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

package me.ahoo.wow.clickhouse.sink

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ClickHouseCatalogRetryTest {
    private val statements = RecordingStatements()

    @Test
    fun `retryPreparation should handle auto creation, settled no-op, and ddl none before first prepare`(): Unit =
        runTest {
            var failCatalogInsert = false
            val tracked = object : ClickHouseStatements by statements {
                override suspend fun insert(table: String, token: String, write: (java.io.OutputStream) -> Unit) {
                    if (failCatalogInsert && table.endsWith("`${ClickHouseCatalog.TABLE}`")) {
                        throw IllegalStateException("transient catalog failure")
                    }
                    statements.insert(table, token, write)
                }
            }

            // Ddl.AUTO: retryPreparation before prepare() runs prepare(); once prepared it is a no-op.
            val autoSink = ClickHouseSinks(tracked, CatalogFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.AUTO))
                .sinkOf("crm", "member")
            statements.create(autoSink.schema)
            statements.tables["default.${ClickHouseCatalog.TABLE}"] = ClickHouseCatalog.COLUMNS
            autoSink.prepared.assert().isFalse()
            autoSink.retryPreparation()
            autoSink.prepared.assert().isTrue()
            val executedWhenSettled = statements.executed.size
            autoSink.retryPreparation()
            statements.executed.size.assert().isEqualTo(executedWhenSettled)

            // Ddl.AUTO: after prepare() fails on wow_catalog, retryPreparation runs catalog DDL, migration, and describe.
            failCatalogInsert = true
            val autoRetry = ClickHouseSinks(tracked, CatalogFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.AUTO))
                .sinkOf("crm", "store")
            statements.create(autoRetry.schema)
            autoRetry.prepare()
            autoRetry.prepared.assert().isFalse()
            failCatalogInsert = false
            autoRetry.retryPreparation()
            autoRetry.prepared.assert().isTrue()
            autoRetry.preparationIssues().assert().isEmpty()

            // Ddl.NONE: retryPreparation before prepare() calls prepare(); settled retry is a no-op.
            failCatalogInsert = true
            val noneSink = ClickHouseSinks(tracked, CatalogFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.NONE))
                .sinkOf("crm", "member")
            noneSink.prepared.assert().isFalse()
            noneSink.retryPreparation()
            noneSink.prepared.assert().isFalse()
            failCatalogInsert = false
            noneSink.retryPreparation()
            noneSink.prepared.assert().isTrue()
            noneSink.retryPreparation()
            noneSink.prepared.assert().isTrue()
        }

    @Test
    fun `validator isSteadyState shares additiveCatalogColumns with catalog writer`(): Unit = runTest {
        val sink = ClickHouseSinks(statements, CatalogFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.VALIDATE))
            .sinkOf("crm", "member")
        statements.create(sink.schema)
        statements.tables["default.${ClickHouseCatalog.TABLE}"] = ClickHouseCatalog.COLUMNS
        statements.comments["default.${ClickHouseCatalog.TABLE}"] = ClickHouseSinkSchema.FORMAT_COMMENT
        val snap = statements.snapshot(
            sink.schema.database,
            sink.schema.expected.map { it.name } + ClickHouseCatalog.TABLE,
        )
        val future = listOf(ClickHouseColumn("future_col", "String"))
        val lineage = FlatLineage(listOf(sink.schema.flatFingerprint))
        // Control: with no additive columns required, the exact same snapshot is steady state.
        ClickHouseSinkValidator(sink.schema, statements, emptyList())
            .isSteadyState(snap, lineage)
            .assert().isTrue()
        ClickHouseSinkValidator(sink.schema, statements, future)
            .isSteadyState(snap, lineage)
            .assert().isFalse()
    }

    @Test
    fun `catalog writer should guard non-catalog tables, rethrow cancellation, and survive diagnostic failures`(): Unit =
        runTest {
            val aggregate = CatalogFixtures.MANIFEST.contexts.single().aggregates.first()
            val sink = ClickHouseSinks(statements, CatalogFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.VALIDATE))
                .sinkOf("crm", "member")
            statements.create(sink.schema)

            // addMissingColumns returns early when wow_catalog lacks format or fingerprint.
            val entries = { CatalogEntries.of(CatalogFixtures.MANIFEST, aggregate, sink.schema) }
            val future = listOf(ClickHouseColumn("future_col", "String"))
            val writer =
                ClickHouseCatalogWriter(sink.schema, statements, entries, "inst-1", additiveCatalogColumns = future)
            statements.tables["default.${ClickHouseCatalog.TABLE}"] = listOf(ClickHouseColumn("format", "UInt16"))
            val executedBefore = statements.executed.size
            writer.addMissingColumns()
            statements.executed.size.assert().isEqualTo(executedBefore)

            // addMissingColumns rethrows CancellationException from execute() when wow_catalog lacks an additive column.
            statements.tables["default.${ClickHouseCatalog.TABLE}"] = ClickHouseCatalog.COLUMNS
            val cancelling = object : ClickHouseStatements by statements {
                override suspend fun execute(sql: String): Unit = throw CancellationException("cancelled")
            }
            val cancelWriter =
                ClickHouseCatalogWriter(sink.schema, cancelling, entries, "inst-1", additiveCatalogColumns = future)
            assertThrows<CancellationException> { cancelWriter.addMissingColumns() }

            // Diagnostic snapshot inspection failure degrades cleanly to reporting the original error class.
            val failingSnapshot = object : ClickHouseStatements by statements {
                override suspend fun insert(table: String, token: String, write: (java.io.OutputStream) -> Unit) {
                    if (table.endsWith("`${ClickHouseCatalog.TABLE}`")) {
                        throw IllegalStateException("write failed")
                    }
                    statements.insert(table, token, write)
                }

                override suspend fun snapshot(database: String, names: Collection<String>): TableMetadataSnapshot {
                    if (ClickHouseCatalog.TABLE in names) throw IllegalStateException("snapshot failed")
                    return statements.snapshot(database, names)
                }
            }
            val columnsWriter = ClickHouseCatalogWriter(
                sink.schema,
                failingSnapshot,
                { CatalogEntries.of(CatalogFixtures.MANIFEST, aggregate, sink.schema) },
                "inst-1",
                additiveCatalogColumns = ClickHouseCatalog.ADDITIVE_COLUMNS,
            )
            columnsWriter.describe().assert().isFalse()
            @Suppress("UNCHECKED_CAST")
            val errorDetail = columnsWriter.issues()[ClickHouseCatalogWriter.CATALOG] as Map<String, Any?>
            errorDetail["error"].assert().isEqualTo(IllegalStateException::class.java.name)

            // Missing columns without an engine still report missing columns cleanly.
            statements.tables["default.${ClickHouseCatalog.TABLE}"] =
                ClickHouseCatalog.COLUMNS.filterNot { it.name == "fingerprint" }
            statements.engines.remove(ClickHouseCatalog.TABLE)
            val missingColStatements = object : ClickHouseStatements by statements {
                override suspend fun insert(table: String, token: String, write: (java.io.OutputStream) -> Unit) {
                    if (table.endsWith("`${ClickHouseCatalog.TABLE}`")) {
                        throw IllegalStateException("missing column")
                    }
                    statements.insert(table, token, write)
                }
            }
            val engineWriter = ClickHouseCatalogWriter(
                sink.schema,
                missingColStatements,
                { CatalogEntries.of(CatalogFixtures.MANIFEST, aggregate, sink.schema) },
                "inst-1",
                additiveCatalogColumns = ClickHouseCatalog.ADDITIVE_COLUMNS,
            )
            engineWriter.describe().assert().isFalse()
            @Suppress("UNCHECKED_CAST")
            val missingDetail = engineWriter.issues()[ClickHouseCatalogWriter.CATALOG] as Map<String, Any?>
            @Suppress("UNCHECKED_CAST")
            (missingDetail["missingColumns"] as List<String>).assert().containsExactly("fingerprint")
        }

    @Test
    fun `addMissingColumns records migration failure into CatalogIssue and clears once migration succeeds`(): Unit =
        runTest {
            val aggregate = CatalogFixtures.MANIFEST.contexts.single().aggregates.first()
            val sink = ClickHouseSinks(statements, CatalogFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.VALIDATE))
                .sinkOf("crm", "member")
            statements.create(sink.schema)
            statements.tables["default.${ClickHouseCatalog.TABLE}"] = ClickHouseCatalog.COLUMNS
            var failAlter = true
            val alterStatements = object : ClickHouseStatements by statements {
                override suspend fun execute(sql: String) {
                    if (failAlter && sql.startsWith("ALTER TABLE")) {
                        throw IllegalStateException("secret alter privilege message")
                    }
                    statements.execute(sql)
                }
            }
            val future = listOf(ClickHouseColumn("future_col", "String"))
            val writer = ClickHouseCatalogWriter(
                sink.schema,
                alterStatements,
                { CatalogEntries.of(CatalogFixtures.MANIFEST, aggregate, sink.schema) },
                "inst-1",
                additiveCatalogColumns = future,
            )

            writer.addMissingColumns()
            val issues = writer.issues()
            issues.isEmpty().assert().isFalse()
            issues.toString().assert()
                .contains("future_col")
                .contains(IllegalStateException::class.java.name)
                .doesNotContain("secret alter privilege message")

            // A subsequent successful describe() must not erase an unresolved migration failure.
            writer.describe().assert().isTrue()
            writer.issues().isEmpty().assert().isFalse()

            // Once the ALTER succeeds, the migration issue clears cleanly.
            failAlter = false
            writer.addMissingColumns()
            writer.issues().assert().isEmpty()
        }

    @Test
    fun `an unsettled migration stands beside a failed description, ends with the table, and lets a fatal error escape`(): Unit =
        runTest {
            val aggregate = CatalogFixtures.MANIFEST.contexts.single().aggregates.first()
            val sink = ClickHouseSinks(statements, CatalogFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.VALIDATE))
                .sinkOf("crm", "member")
            statements.create(sink.schema)
            statements.tables["default.${ClickHouseCatalog.TABLE}"] = ClickHouseCatalog.COLUMNS
            var alterFailure: Exception = IllegalStateException("denied")
            val alterStatements = object : ClickHouseStatements by statements {
                override suspend fun execute(sql: String): Unit = throw alterFailure
            }
            val writer = ClickHouseCatalogWriter(
                sink.schema,
                alterStatements,
                { CatalogEntries.of(CatalogFixtures.MANIFEST, aggregate, sink.schema) },
                "inst-1",
                additiveCatalogColumns = listOf(ClickHouseColumn("future_col", "String")),
            )

            writer.addMissingColumns()
            statements.failCatalog = IllegalStateException("unwritable")
            writer.describe().assert().isFalse()
            writer.issues().keys.assert()
                .containsExactly(ClickHouseCatalogWriter.CATALOG, ClickHouseCatalogWriter.CATALOG_MIGRATION)
            statements.failCatalog = null
            writer.describe().assert().isTrue()
            writer.issues().keys.assert().containsExactly(ClickHouseCatalogWriter.CATALOG_MIGRATION)

            // A wrapped fatal error is the node's to end on, not a migration to try again.
            alterFailure = IllegalStateException("wrapped", OutOfMemoryError("alter-oom"))
            assertThrows<OutOfMemoryError> { writer.addMissingColumns() }.message.assert().isEqualTo("alter-oom")

            // Without a wow_catalog there is nothing to migrate.
            statements.tables.remove("default.${ClickHouseCatalog.TABLE}")
            writer.addMissingColumns()
            writer.migrationIssue.assert().isNull()

            // settleMigration clears migrationIssue when an external actor adds the missing column before a steady-state recheck.
            statements.tables["default.${ClickHouseCatalog.TABLE}"] = ClickHouseCatalog.COLUMNS
            alterFailure = IllegalStateException("denied again")
            writer.addMissingColumns()
            writer.migrationIssue.assert().isNotNull()

            // Snapshot still lacking future_col leaves migrationIssue set.
            val stillMissing = statements.snapshot(sink.schema.database, listOf(ClickHouseCatalog.TABLE))
            writer.settleMigration(stillMissing)
            writer.migrationIssue.assert().isNotNull()

            // Once an operator adds future_col externally, settleMigration clears migrationIssue cleanly.
            statements.tables["default.${ClickHouseCatalog.TABLE}"] =
                ClickHouseCatalog.COLUMNS + ClickHouseColumn("future_col", "String")
            val migrated = statements.snapshot(sink.schema.database, listOf(ClickHouseCatalog.TABLE))
            writer.settleMigration(migrated)
            writer.migrationIssue.assert().isNull()
            writer.issues().assert().isEmpty()
        }
}
