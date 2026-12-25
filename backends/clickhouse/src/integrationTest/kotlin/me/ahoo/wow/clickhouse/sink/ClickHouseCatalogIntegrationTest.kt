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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkIntegrationTest.Companion.client
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkIntegrationTest.Companion.execute
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.GovernedAggregates
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * The Sink's `wow_catalog` rows on a ClickHouse server (decision D241 ②): one per table, with the table's uuid, the
 * account that wrote it, and a column hash that the table's own columns reproduce.
 */
class ClickHouseCatalogIntegrationTest {
    private val database = "wow_catalog_${databases.incrementAndGet()}"

    init {
        execute("CREATE DATABASE IF NOT EXISTS $database")
    }

    private fun sinks(ddl: Ddl = Ddl.AUTO) =
        ClickHouseSinks(
            ClientStatements(client),
            CatalogFixtures.MANIFEST,
            ClickHouseSinkOptions(database = database, ddl = ddl),
        )

    @Test
    fun `each table should get a row that its own metadata confirms`(): Unit = runTest {
        sinks().sinkOf("crm", "member").write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
        val rows = client.queryAll(
            "SELECT `table`, toString(table_uuid) AS uuid, role, context, aggregate, writer, columns_hash, " +
                "arrayStringConcat(arrayMap(c -> concat(c.name, ':', c.type), `columns`), ',') AS column_specs, " +
                "currentUser() AS me FROM $database.wow_catalog FINAL ORDER BY `table`",
        )
        rows.map { it.getString("table") }.assert().containsExactly(
            "crm__member__events",
            "crm__member__state",
            "crm__member__state_events",
            "crm__member__state_flat",
        )
        val statements = ClientStatements(client)
        rows.forEach { row ->
            val table = row.getString("table")
            val tableColumns = statements.columns(database, table)
            row.getString("uuid").assert().isEqualTo(statements.uuid(database, table))
            row.getString("writer").assert().isEqualTo(row.getString("me"))
            row.getString("context").assert().isEqualTo("crm")
            row.getString("aggregate").assert().isEqualTo("member")
            row.getString("columns_hash").assert().describedAs(table)
                .isEqualTo(ClickHouseCatalog.columnsHash(tableColumns))
            row.getString("column_specs").assert().describedAs(table)
                .isEqualTo(tableColumns.joinToString(",") { "${it.name}:${it.type}" })
        }
        val sensitive = client.queryAll(
            "SELECT s.path AS path, s.level AS level, s.mask AS mask FROM $database.wow_catalog FINAL " +
                "ARRAY JOIN sensitive AS s WHERE `table` = 'crm__member__state_flat'",
        ).single()
        sensitive.getString("path").assert().isEqualTo("phone")
        sensitive.getString("level").assert().isEqualTo("display")
        sensitive.getString("mask").assert().isEqualTo("""{"keepPrefix":3,"keepSuffix":4}""")
        val stateDeclared = client.queryAll(
            "SELECT path FROM $database.wow_catalog FINAL ARRAY JOIN declared_paths AS path " +
                "WHERE `table` = 'crm__member__state' ORDER BY path",
        ).map { it.getString("path") }
        stateDeclared.assert().contains("state.phone", "state.address.street", "state.cards.{key}")
        client.queryAll(
            "SELECT length(declared_paths) AS n FROM $database.wow_catalog FINAL " +
                "WHERE `table` = 'crm__member__state_flat'",
        ).single().getLong("n").assert().isEqualTo(0)
    }

    @Test
    fun `a fresh wow_catalog should have the declared columns and record access policy metadata`(): Unit =
        runTest {
            val statements = ClientStatements(client)
            val manifest = governedMemberManifest()
            val governed = governedMemberPolicy(manifest)

            // Eager prepare() alone (zero events written) creates wow_catalog and records access metadata.
            ClickHouseSinks(
                ClientStatements(client),
                manifest,
                ClickHouseSinkOptions(database = database, ddl = Ddl.AUTO),
                governed,
            ).sinkOf("crm", "member").prepare()

            statements.columns(database, ClickHouseCatalog.TABLE).map { it.name }.assert()
                .isEqualTo(ClickHouseCatalog.COLUMNS.map { it.name })

            val stateRow = client.queryAll(
                "SELECT `table`, access, access_policy_mode, access_policy_digest, access_policy_rule, " +
                    "path_types, arrayMap(a -> a.name, access_attributes) AS attr_names " +
                    "FROM $database.wow_catalog FINAL WHERE `table` = 'crm__member__state'",
            ).single()
            stateRow.getString("access").assert().isEqualTo(ClickHouseCatalog.ACCESS_POLICY)
            stateRow.getString("access_policy_mode").assert().isEqualTo("declarative")
            stateRow.getString("access_policy_digest").assert().hasSize(64)
            stateRow.getString("access_policy_rule").assert().contains("department")
            stateRow.getString("path_types").assert().contains("\"path\":\"state.phone\"")
            stateRow.getString("attr_names").assert().contains("owner", "space", "department")

            // Re-running prepare() on a fresh sink after expiry inserts duplicate rows that FINAL collapses to one per table.
            Thread.sleep(25L)
            val (secondSinks, secondInserts) = countingSinks(
                ddl = Ddl.AUTO,
                manifest = manifest,
                governed = governed,
                catalogRefreshEvery = 1.milliseconds,
            )
            secondSinks.sinkOf("crm", "member").prepare()
            secondInserts.get().assert().isEqualTo(1)
            client.queryAll("SELECT count() AS n FROM $database.wow_catalog FINAL").single().getLong("n")
                .assert().isEqualTo(4L)
        }

    private fun governedMemberManifest() = CatalogFixtures.MANIFEST.copyWith(
        contexts = CatalogFixtures.MANIFEST.contexts.map { context ->
            context.copyWith(
                aggregates = context.aggregates.map { aggregate ->
                    if (aggregate.name == CatalogFixtures.MEMBER.name) {
                        aggregate.copyWith(
                            access = listOf(
                                AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING),
                            ),
                        )
                    } else {
                        aggregate
                    }
                },
            )
        },
    )

    private data class MemberAccessState(val department: String)

    private fun governedMemberPolicy(manifest: Manifest): GovernedAggregates {
        val department = AccessAttribute.single<MemberAccessState, String>("department", String::class.java)
        val policy = accessPolicy<MemberAccessState> {
            read(anyOf(callerHasRole("auditor"), department eq callerClaim("dept")))
            write(denyAll())
        }
        return AccessPolicies.of(
            manifest = manifest,
            contexts = setOf(CatalogFixtures.MEMBER.context),
            policies = listOf(policy),
            aggregatesOf = { listOf(CatalogFixtures.MEMBER) },
        ).governedAggregates()
    }

    @Test
    fun `another node writing the same content should leave one row per table`(): Unit = runTest {
        val (first, firstInserts) = countingSinks(Ddl.AUTO)
        first.sinkOf("crm", "member").write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
        firstInserts.get().assert().isEqualTo(1)

        Thread.sleep(25L)
        val (second, secondInserts) = countingSinks(Ddl.VALIDATE, catalogRefreshEvery = 1.milliseconds)
        second.sinkOf("crm", "member").write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 2)))
        secondInserts.get().assert().isEqualTo(1)

        Thread.sleep(25L)
        val (third, thirdInserts) = countingSinks(Ddl.NONE, catalogRefreshEvery = 1.milliseconds)
        third.sinkOf("crm", "member").write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 3)))
        thirdInserts.get().assert().isEqualTo(1)

        client.queryAll("SELECT count() AS n FROM $database.wow_catalog FINAL").single().getLong("n")
            .assert().isEqualTo(4)
    }

    /** The writer of a row is its account's name and no other, and no account's row takes the place of another's. */
    @Test
    fun `a row says its own account as its writer, and replaces no other account's`(): Unit = runTest {
        sinks().sinkOf("crm", "member").prepare()
        fun insertAsOther() = execute(
            "INSERT INTO $database.wow_catalog ($COPIED, written_at, writer) " +
                "SELECT $COPIED, now64(3) + INTERVAL 1 DAY, 'another' FROM $database.wow_catalog " +
                "SETTINGS insert_allow_materialized_columns = 1",
        )
        assertThrows<Exception> { insertAsOther() }.stackTraceToString().assert()
            .contains(ClickHouseCatalog.WRITER_CONSTRAINT)

        // Rows of two accounts in one table, as a table without the constraint could hold them.
        execute("ALTER TABLE $database.wow_catalog DROP CONSTRAINT ${ClickHouseCatalog.WRITER_CONSTRAINT}")
        insertAsOther()
        execute("OPTIMIZE TABLE $database.wow_catalog FINAL")
        client.queryAll("SELECT writer, count() AS n FROM $database.wow_catalog FINAL GROUP BY writer")
            .associate { it.getString("writer") to it.getLong("n") }.assert()
            .isEqualTo(mapOf(me() to 4L, "another" to 4L))
    }

    private fun me(): String = client.queryAll("SELECT currentUser() AS me").single().getString("me")

    @Test
    fun `without wow_catalog the sink should write its records all the same and report no issue`(): Unit = runTest {
        sinks().sinkOf("crm", "member").prepare()
        execute("DROP TABLE $database.wow_catalog")
        val sink = sinks(Ddl.VALIDATE).sinkOf("crm", "member")
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
        client.queryAll("SELECT count() AS n FROM $database.crm__member__state_events").single().getLong("n")
            .assert().isEqualTo(1)
        sink.prepared.assert().isTrue()
        sink.preparationIssues().assert().isEmpty()
    }

    @Test
    fun `a wow_catalog missing a column under validate should write records, name the table and column, and recover without a commit`(): Unit =
        runTest {
            sinks().sinkOf("crm", "member").prepare()
            execute("ALTER TABLE $database.wow_catalog DROP COLUMN ${ClickHouseCatalog.ACCESS_POLICY_RULE}")
            execute("TRUNCATE TABLE $database.wow_catalog")

            val sink = sinks(Ddl.VALIDATE).sinkOf("crm", "member")
            sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
            client.queryAll("SELECT count() AS n FROM $database.crm__member__state_events").single().getLong("n")
                .assert().isEqualTo(1)

            sink.prepared.assert().isFalse()
            @Suppress("UNCHECKED_CAST")
            val detail = sink.preparationIssues()[ClickHouseCatalogWriter.CATALOG] as Map<String, Any?>
            detail["database"].assert().isEqualTo(database)
            @Suppress("UNCHECKED_CAST")
            (detail["tables"] as List<String>).assert().contains(
                "crm__member__state_events",
                "crm__member__state",
                "crm__member__events",
                "crm__member__state_flat",
            )
            @Suppress("UNCHECKED_CAST")
            (detail["missingColumns"] as List<String>).assert().containsExactly(ClickHouseCatalog.ACCESS_POLICY_RULE)
            client.queryAll("SELECT count() AS n FROM $database.wow_catalog FINAL").single().getLong("n")
                .assert().isEqualTo(0)

            // Restore the missing column; retryPreparation records all rows without any new commit.
            execute(
                "ALTER TABLE $database.wow_catalog ADD COLUMN IF NOT EXISTS " +
                    "`${ClickHouseCatalog.ACCESS_POLICY_RULE}` String",
            )
            sink.retryPreparation()
            sink.prepared.assert().isTrue()
            sink.preparationIssues().assert().isEmpty()
            client.queryAll("SELECT count() AS n FROM $database.wow_catalog FINAL").single().getLong("n")
                .assert().isEqualTo(4)
        }

    private fun countingSinks(
        ddl: Ddl = Ddl.AUTO,
        manifest: Manifest = CatalogFixtures.MANIFEST,
        governed: GovernedAggregates? = null,
        catalogRefreshEvery: Duration = 15.minutes,
    ): Pair<ClickHouseSinks, AtomicInteger> {
        val inserts = AtomicInteger()
        val base = ClientStatements(client)
        val tracked = object : BatchedClickHouseStatements by base {
            override suspend fun insert(table: String, body: ByteArray, token: String) {
                if (table.endsWith("`${ClickHouseCatalog.TABLE}`")) {
                    inserts.incrementAndGet()
                }
                base.insert(table, body, token)
            }

            override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
                if (table.endsWith("`${ClickHouseCatalog.TABLE}`")) {
                    inserts.incrementAndGet()
                }
                base.insert(table, token, write)
            }
        }
        return ClickHouseSinks(
            tracked,
            manifest,
            ClickHouseSinkOptions(database = database, ddl = ddl),
            governed = governed,
            catalogRefreshEvery = catalogRefreshEvery,
        ) to inserts
    }

    private fun rawCatalogCount(): Long =
        client.queryAll("SELECT count() AS n FROM $database.wow_catalog").single().getLong("n")

    private fun maxCatalogWrittenAt(): String =
        client.queryAll("SELECT toString(max(written_at)) AS ts FROM $database.wow_catalog").single().getString("ts")

    @Test
    fun `restarting a sink skips wow_catalog inserts while fresh and inserts again on rollback, uuid change, or expiry`(): Unit =
        runTest {
            // 1. Initial startup inserts all 4 rows into wow_catalog.
            val (firstSinks, firstInserts) = countingSinks(Ddl.AUTO)
            firstSinks.sinkOf("crm", "member").prepare()
            firstInserts.get().assert().isEqualTo(1)
            rawCatalogCount().assert().isEqualTo(4L)
            val initialMaxWrittenAt = maxCatalogWrittenAt()

            // 2. Restarted / second pods (AUTO, VALIDATE, NONE) perform zero wow_catalog inserts; max(written_at) stays unchanged.
            Thread.sleep(25L)
            listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                val (restartedSinks, restartedInserts) = countingSinks(ddl)
                val restarted = restartedSinks.sinkOf("crm", "member")
                restarted.prepare()
                restarted.prepared.assert().describedAs(ddl.name).isTrue()
                restarted.preparationIssues().assert().describedAs(ddl.name).isEmpty()
                restartedInserts.get().assert().describedAs(ddl.name).isEqualTo(0)
            }
            rawCatalogCount().assert().isEqualTo(4L)
            maxCatalogWrittenAt().assert().isEqualTo(initialMaxWrittenAt)

            // 3. Schema/policy upgrade (v2) inserts new rows; rolling back to v1 sees v2 as latest and forces a fresh v1 insert.
            Thread.sleep(25L)
            val v2Manifest = governedMemberManifest()
            val v2Policy = governedMemberPolicy(v2Manifest)
            val (v2Sinks, v2Inserts) = countingSinks(Ddl.AUTO, manifest = v2Manifest, governed = v2Policy)
            v2Sinks.sinkOf("crm", "member").prepare()
            v2Inserts.get().assert().isEqualTo(1)
            val afterV2MaxWrittenAt = maxCatalogWrittenAt()
            afterV2MaxWrittenAt.assert().isNotEqualTo(initialMaxWrittenAt)

            Thread.sleep(25L)
            val (rollbackSinks, rollbackInserts) = countingSinks(Ddl.NONE, manifest = CatalogFixtures.MANIFEST)
            rollbackSinks.sinkOf("crm", "member").prepare()
            rollbackInserts.get().assert().isEqualTo(1)
            val afterRollbackMaxWrittenAt = maxCatalogWrittenAt()
            afterRollbackMaxWrittenAt.assert().isNotEqualTo(afterV2MaxWrittenAt)

            // 4. Replacing a view (changing its table_uuid) forces a fresh insert on restart.
            Thread.sleep(25L)
            val flatViewSql = firstSinks.schemaOf(CatalogFixtures.MEMBER)
                .flatView(FlatLineage(listOf(firstSinks.schemaOf(CatalogFixtures.MEMBER).flatFingerprint)))
            execute("DROP VIEW $database.crm__member__state_flat")
            execute(flatViewSql)
            val (afterRecreateSinks, afterRecreateInserts) = countingSinks(Ddl.VALIDATE)
            afterRecreateSinks.sinkOf("crm", "member").prepare()
            afterRecreateInserts.get().assert().isEqualTo(1)
            val afterRecreateMaxWrittenAt = maxCatalogWrittenAt()
            afterRecreateMaxWrittenAt.assert().isNotEqualTo(afterRollbackMaxWrittenAt)

            // 5. Expired catalogRefreshEvery forces a fresh insert on restart.
            Thread.sleep(50L)
            val (expiredSinks, expiredInserts) = countingSinks(Ddl.VALIDATE, catalogRefreshEvery = 10.milliseconds)
            expiredSinks.sinkOf("crm", "member").prepare()
            expiredInserts.get().assert().isEqualTo(1)
            maxCatalogWrittenAt().assert().isNotEqualTo(afterRecreateMaxWrittenAt)
        }

    private companion object {
        val databases = AtomicInteger()

        /** Every column an insert names, but the time of writing. */
        val COPIED = ClickHouseCatalog.COLUMNS.map { it.name }
            .filter { it != ClickHouseCatalog.WRITER && it != "written_at" }.joinToString(", ") { "`$it`" }
    }
}
