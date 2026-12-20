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
import java.util.concurrent.atomic.AtomicInteger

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
            row.getString("uuid").assert().isEqualTo(statements.uuid(database, table))
            row.getString("writer").assert().isEqualTo(row.getString("me"))
            row.getString("context").assert().isEqualTo("crm")
            row.getString("aggregate").assert().isEqualTo("member")
            row.getString("columns_hash").assert().describedAs(table)
                .isEqualTo(ClickHouseCatalog.columnsHash(statements.columns(database, table)))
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
    fun `a fresh wow_catalog should have the declared columns and a legacy table should be migrated additively (#9607)`(): Unit =
        runTest {
            sinks(Ddl.AUTO).sinkOf("crm", "member").write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
            val statements = ClientStatements(client)
            statements.columns(database, ClickHouseCatalog.TABLE).map { it.name }.assert()
                .isEqualTo(ClickHouseCatalog.COLUMNS.map { it.name })

            // Simulate a pre-rc.18 wow_catalog ending at declared_paths, written_at, writer plus a custom column.
            execute("DROP TABLE $database.wow_catalog")
            val legacyColumns = ClickHouseCatalog.COLUMNS.filterNot { it.name in ACCESS_MIGRATION_COLUMNS } +
                ClickHouseColumn("operator_note", "String")
            execute(
                "CREATE TABLE $database.wow_catalog (" +
                    legacyColumns.joinToString(", ") { "`${it.name}` ${it.type}" } +
                    ") ENGINE = ReplacingMergeTree(written_at) ORDER BY (`database`, `table`, fingerprint)",
            )

            val manifest = governedMemberManifest()
            val governed = governedMemberPolicy(manifest)

            // Eager prepare() alone (zero events written) migrates wow_catalog and records access metadata.
            ClickHouseSinks(
                ClientStatements(client),
                manifest,
                ClickHouseSinkOptions(database = database, ddl = Ddl.AUTO),
                governed,
            ).sinkOf("crm", "member").prepare()

            statements.columns(database, ClickHouseCatalog.TABLE).map { it.name }.assert().contains(
                ClickHouseCatalog.ACCESS_ATTRIBUTES,
                ClickHouseCatalog.ACCESS_POLICY_MODE,
                ClickHouseCatalog.ACCESS_POLICY_DIGEST,
                ClickHouseCatalog.ACCESS_POLICY_RULE,
                "operator_note",
            )

            val stateRow = client.queryAll(
                "SELECT `table`, access, access_policy_mode, access_policy_digest, access_policy_rule, " +
                    "arrayMap(a -> a.name, access_attributes) AS attr_names FROM $database.wow_catalog FINAL " +
                    "WHERE `table` = 'crm__member__state'",
            ).single()
            stateRow.getString("access").assert().isEqualTo(ClickHouseCatalog.ACCESS_POLICY)
            stateRow.getString("access_policy_mode").assert().isEqualTo("declarative")
            stateRow.getString("access_policy_digest").assert().hasSize(64)
            stateRow.getString("access_policy_rule").assert().contains("department")
            stateRow.getString("attr_names").assert().contains("owner", "space", "department")

            // Re-running prepare() on a fresh sink instance is idempotent and leaves one row per table.
            ClickHouseSinks(
                ClientStatements(client),
                manifest,
                ClickHouseSinkOptions(database = database, ddl = Ddl.AUTO),
                governed,
            ).sinkOf("crm", "member").prepare()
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
        sinks().sinkOf("crm", "member").write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
        sinks(Ddl.VALIDATE).sinkOf("crm", "member").write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 2)))
        sinks(Ddl.NONE).sinkOf("crm", "member").write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 3)))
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

    /** The steps of `operate/clickhouse.md`: the rows keep their writers, and those no running sink would write again. */
    @Test
    fun `an existing wow_catalog is given the constraint in place, and copied into one with the key`(): Unit = runTest {
        val statements = ClientStatements(client)
        val ddl = ClickHouseCatalog.ddl(database)
        val bare = ddl.replace(Regex(",\n +CONSTRAINT .*"), "")
        suspend fun definition() = statements.definition(database, ClickHouseCatalog.TABLE).orEmpty()
        suspend fun keyWarning() =
            ClickHouseCatalog.keyWarningOf(database, statements.engine(database, ClickHouseCatalog.TABLE)!!)
        execute(bare.replace("fingerprint, writer)", "fingerprint)"))
        ClickHouseCatalog.isCatalog(definition()).assert().isTrue()
        ClickHouseCatalog.checksWriter(definition()).assert().isFalse()
        sinks().sinkOf("crm", "member").prepare()
        ClickHouseCatalog.checksWriter(definition()).assert().isTrue()
        execute("ALTER TABLE $database.wow_catalog DROP CONSTRAINT ${ClickHouseCatalog.WRITER_CONSTRAINT}")
        sinks(Ddl.VALIDATE).sinkOf("crm", "member").prepare()
        ClickHouseCatalog.checksWriter(definition()).assert().isFalse()
        keyWarning().assert().contains("is ordered by (database, `table`, fingerprint)")

        execute(bare.replace("`wow_catalog`", "`wow_catalog_new`"))
        execute("INSERT INTO $database.wow_catalog (`table`, fingerprint) VALUES ('crm_retired_state', 'f')")
        execute(
            "INSERT INTO $database.wow_catalog_new ($COPIED, written_at, writer) " +
                "SELECT $COPIED, written_at, writer FROM $database.wow_catalog FINAL " +
                "SETTINGS insert_allow_materialized_columns = 1",
        )
        execute("EXCHANGE TABLES $database.wow_catalog AND $database.wow_catalog_new")
        execute("DROP TABLE $database.wow_catalog_new")
        sinks().sinkOf("crm", "member").prepare()
        keyWarning().assert().isNull()
        ClickHouseCatalog.checksWriter(definition()).assert().isTrue()
        client.queryAll("SELECT count() AS n, uniqExact(writer) AS writers FROM $database.wow_catalog FINAL").single()
            .let { it.getLong("n") to it.getLong("writers") }.assert().isEqualTo(5L to 1L)
        statements.definition(database, "absent").assert().isNull()
    }

    private fun me(): String = client.queryAll("SELECT currentUser() AS me").single().getString("me")

    @Test
    fun `without wow_catalog the sink should write its records all the same`(): Unit = runTest {
        sinks().sinkOf("crm", "member").prepare()
        execute("DROP TABLE $database.wow_catalog")
        sinks(Ddl.VALIDATE).sinkOf("crm", "member").write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
        client.queryAll("SELECT count() AS n FROM $database.crm__member__state_events").single().getLong("n")
            .assert().isEqualTo(1)
    }

    private companion object {
        val databases = AtomicInteger()

        /** Every column an insert names, but the time of writing. */
        val COPIED = ClickHouseCatalog.COLUMNS.map { it.name }
            .filter { it != ClickHouseCatalog.WRITER && it != "written_at" }.joinToString(", ") { "`$it`" }

        val ACCESS_MIGRATION_COLUMNS = setOf(
            ClickHouseCatalog.ACCESS_ATTRIBUTES,
            ClickHouseCatalog.ACCESS_POLICY_MODE,
            ClickHouseCatalog.ACCESS_POLICY_DIGEST,
            ClickHouseCatalog.ACCESS_POLICY_RULE,
        )
    }
}
