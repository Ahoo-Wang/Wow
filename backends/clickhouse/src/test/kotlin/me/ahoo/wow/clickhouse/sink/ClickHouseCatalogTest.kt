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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clickhouse.client.api.ServerException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.policy.GovernedAggregates
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.milliseconds

class ClickHouseCatalogTest {
    private val statements = RecordingStatements()

    private fun sinks(
        options: ClickHouseSinkOptions = ClickHouseSinkOptions(),
        governed: GovernedAggregates? = null,
    ) = ClickHouseSinks(statements, CatalogFixtures.MANIFEST, options, governed)

    @Test
    fun `each entry should say whether an access policy decides the aggregate's rows, empty when unknown`() {
        val governed = sinks(governed = { it == CatalogFixtures.MEMBER })
        governed.catalogOf(CatalogFixtures.MEMBER).map { it.access }.distinct().assert()
            .containsExactly(ClickHouseCatalog.ACCESS_POLICY)
        governed.catalogOf(CatalogFixtures.STORE).map { it.access }.distinct().assert()
            .containsExactly(ClickHouseCatalog.ACCESS_DEFAULT)
        val unknown = sinks().catalogOf(CatalogFixtures.MEMBER)
        unknown.map { it.access }.distinct().assert().containsExactly("")
        // A changed answer is another row's content.
        unknown.first().fingerprint.assert().isNotEqualTo(
            governed.catalogOf(CatalogFixtures.MEMBER).first().fingerprint
        )
        val row = WowJson.mapper.readTree(
            ClickHouseCatalog.rowOf("default", governed.catalogOf(CatalogFixtures.MEMBER).first(), "uuid"),
        )
        row["access"].asString().assert().isEqualTo(ClickHouseCatalog.ACCESS_POLICY)
    }

    @Test
    fun `the policies are asked when the sink describes its tables, never while the node assembles its sinks`(): Unit =
        runTest {
            var asked = 0
            val sink = sinks(governed = { asked++ == Int.MIN_VALUE }).sinkOf("crm", "member")
            asked.assert().isEqualTo(0)
            statements.create(sink.schema)
            sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
            asked.assert().isEqualTo(1)
            statements.catalog.single().second.lines().first().assert().contains("\"access\":\"default\"")
        }

    @Test
    fun `the entries should say whose each table is, and what in it is sensitive or refers to an aggregate`() {
        val entries = sinks().catalogOf(CatalogFixtures.MEMBER).associateBy { it.role }
        entries.keys.assert().containsExactly("state_events", "state", "events", "state_flat")
        val state = entries.getValue("state")
        state.table.assert().isEqualTo("crm__member__state")
        state.service.assert().isEqualTo("crm-service")
        state.context.assert().isEqualTo("crm")
        state.aggregate.assert().isEqualTo("member")
        state.ownership.assert().isEqualTo("owner")
        state.tenantColumn.assert().isEqualTo("tenant_id")
        state.ownerColumn.assert().isEqualTo("owner_id")
        state.spaceColumn.assert().isEqualTo("space_id")
        state.sensitive.assert().containsExactlyInAnyOrder(
            CatalogSensitive("state.phone", "display", """{"keepPrefix":3,"keepSuffix":4}"""),
            // The value type's keyword and the property's: the highest level is kept.
            CatalogSensitive("state.address.street", "confidential"),
            CatalogSensitive("state.cards.{key}", "confidential"),
            CatalogSensitive("state.notes", "display"),
            // Computed flat columns on _state and state_numbers (#7468).
            CatalogSensitive("phone", "display", """{"keepPrefix":3,"keepSuffix":4}"""),
            CatalogSensitive("state_numbers", "display"),
        )
        state.references.assert().containsExactlyInAnyOrder(
            CatalogReference("state.referrerId", "crm", "member"),
            CatalogReference("state.storeId", "shop", "store"),
            CatalogReference("referrerId", "crm", "member"),
            CatalogReference("storeId", "shop", "store"),
        )
        state.eventRevisions.assert().isEqualTo(mapOf("member_registered" to 2))
        // The current state's columns as system.columns lists them: the stored ones, then the computed ones.
        val stateTable = sinks().schemaOf(CatalogFixtures.MEMBER).expected.single { it.name == state.table }
        state.columnsHash.assert().isEqualTo(ClickHouseCatalog.columnsHash(stateTable.all))
        state.columns.assert().isEqualTo(stateTable.all.map { CatalogColumn(it.name, it.type) })
        stateTable.computed.assert().isNotEmpty()

        val events = entries.getValue("events")
        // A schedule's command, whole: any command may be scheduled, another context's too (#7433).
        events.sensitive.assert().containsExactly(
            CatalogSensitive("body.phone", "display", "", "member_registered", 2),
            CatalogSensitive("body.command", "confidential", "", "wow.schedule.ScheduleSet", 1),
        )
        events.columnsHash.assert().isEqualTo(ClickHouseCatalog.columnsHash(ClickHouseSinkSchema.EVENT_COLUMNS))
        events.columns.assert().isEqualTo(ClickHouseSinkSchema.EVENT_COLUMNS.map { CatalogColumn(it.name, it.type) })
        entries.getValue("state_events").sensitive.map { it.path }.assert()
            .contains("state.phone", "state_numbers", "events.body.phone", "events.body.command")

        // Only the top-level scalars are flat columns, by the column's name.
        val flat = entries.getValue("state_flat")
        flat.sensitive.assert().containsExactly(
            CatalogSensitive("phone", "display", """{"keepPrefix":3,"keepSuffix":4}""")
        )
        flat.references.assert().containsExactlyInAnyOrder(
            CatalogReference("referrerId", "crm", "member"),
            CatalogReference("storeId", "shop", "store"),
        )

        // A fingerprint per content: the same entry the same, another table another.
        state.fingerprint.assert().isEqualTo(sinks().catalogOf(CatalogFixtures.MEMBER)[1].fingerprint)
            .isNotEqualTo(flat.fingerprint).hasSize(64)
    }

    /**
     * A path whose only mark is a level this version does not know is written with that level: dropped, as it was, the
     * path read as not sensitive in `wow_catalog`, and the catalog showed and served it unmasked.
     */
    @Test
    fun `a path marked only at a level this version does not know should be written with it, never as not sensitive`() {
        @Suppress("UNCHECKED_CAST")
        val state = CatalogFixtures.MANIFEST.defs.getValue("MemberState") as Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        val properties = state.getValue("properties") as Map<String, Any?>
        val notes = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "later"))
        val defs = CatalogFixtures.MANIFEST.defs +
            ("MemberState" to state + ("properties" to properties + ("remark" to notes)))
        val manifest = CatalogFixtures.MANIFEST.copyWith(defs = defs)
        val entries = ClickHouseSinks(statements, manifest, ClickHouseSinkOptions()).catalogOf(CatalogFixtures.MEMBER)
            .associateBy { it.role }
        entries.getValue("state").sensitive.single { it.path == "state.remark" }.level.assert().isEqualTo("later")
        entries.getValue("state").sensitive.single { it.path == "remark" }.level.assert().isEqualTo("later")
        entries.getValue("state").sensitive.single { it.path == "state_numbers" }.level.assert().isEqualTo("later")
        entries.getValue("state_flat").sensitive.single { it.path == "remark" }.level.assert().isEqualTo("later")
    }

    @Test
    fun `a renamed flat column of _state should carry its property's mark under the computed column's name`() {
        @Suppress("UNCHECKED_CAST")
        val state = CatalogFixtures.MANIFEST.defs.getValue("MemberState") as Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        val properties = state.getValue("properties") as Map<String, Any?>
        // `version` collides with _state's stored version column, so FlatColumns names it `state_version`.
        val reserved = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))
        val manifest = CatalogFixtures.MANIFEST.copyWith(
            defs = CatalogFixtures.MANIFEST.defs +
                ("MemberState" to state + ("properties" to properties + ("version" to reserved))),
        )
        val entries = ClickHouseSinks(statements, manifest, ClickHouseSinkOptions()).catalogOf(CatalogFixtures.MEMBER)
            .associateBy { it.role }
        entries.getValue("state").sensitive.assert().contains(
            CatalogSensitive("state.version", "confidential"),
            CatalogSensitive("state_version", "confidential"),
            CatalogSensitive("state_numbers", "confidential"),
        )
        entries.getValue("state_flat").sensitive.assert().contains(CatalogSensitive("state_version", "confidential"))
    }

    @Test
    fun `a root-level sensitive state should also mark state_numbers`() {
        val manifest = CatalogFixtures.MANIFEST.copyWith(
            defs = CatalogFixtures.MANIFEST.defs + (
                "StoreState" to mapOf(
                    "type" to "object",
                    "x-wow-sensitive" to mapOf("level" to "confidential"),
                    "additionalProperties" to mapOf("type" to "number"),
                )
                ),
        )
        val entries = ClickHouseSinks(statements, manifest, ClickHouseSinkOptions()).catalogOf(CatalogFixtures.STORE)
            .associateBy { it.role }
        entries.getValue("state").sensitive.assert().contains(
            CatalogSensitive("state", "confidential"),
            CatalogSensitive("state_numbers", "confidential"),
        )
        entries.getValue("state_events").sensitive.assert().contains(CatalogSensitive("state_numbers", "confidential"))
    }

    /**
     * A level this version does not know is kept as the Manifest wrote it, for a reader that knows it, and ranks above
     * every level this version knows when a path carries two marks: never dropped, which would read as no level.
     */
    @Test
    fun `a level this version does not know should be kept as written, and rank above every known one`() {
        // The street's own type declares a later version's level; the property declares display.
        val later = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "later"))
        val manifest = CatalogFixtures.MANIFEST.copyWith(defs = CatalogFixtures.MANIFEST.defs + ("Street" to later))
        val state = ClickHouseSinks(statements, manifest, ClickHouseSinkOptions()).catalogOf(CatalogFixtures.MEMBER)
            .single { it.role == "state" }
        state.sensitive.single { it.path == "state.address.street" }.level.assert().isEqualTo("later")
    }

    @Test
    fun `a tenant's resource should have no owner column, and without the history only two tables`() {
        val options = ClickHouseSinkOptions(
            aggregates = mapOf(CatalogFixtures.STORE to AggregateSinkOptions(history = false))
        )
        val entries = sinks(options).catalogOf(CatalogFixtures.STORE)
        entries.map { it.role }.assert().containsExactly("state", "state_flat")
        entries.forEach {
            it.ownership.assert().isEqualTo("tenant")
            it.ownerColumn.assert().isEmpty()
            it.sensitive.assert().isEmpty()
        }
    }

    @Test
    fun `the sink should append its tables' rows to wow_catalog once they are created`(): Unit = runTest {
        val sink = sinks().sinkOf("crm", "member")
        statements.create(sink.schema)
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 2)))
        statements.executed.first().assert().isEqualTo(ClickHouseCatalog.ddl("default"))
        val (table, body, token) = statements.catalog.single()
        table.assert().isEqualTo("`default`.`wow_catalog`")
        token.assert().startsWith("catalog:")
        val rows = body.trimEnd().lines().map { WowJson.mapper.readTree(it) }
        rows.map { it["table"].asString() }.assert()
            .containsExactly(
                "crm__member__state_events",
                "crm__member__state",
                "crm__member__events",
                "crm__member__state_flat"
            )
        val row = rows[1]
        row["format"].asInt().assert().isEqualTo(ClickHouseCatalog.FORMAT)
        row["database"].asString().assert().isEqualTo("default")
        row["table_uuid"].asString().assert().isEqualTo(statements.uuidOf("crm__member__state"))
        row["sensitive"].values().map { it["path"].asString() }.assert().contains("state.phone")
        row["references"].values().first()["aggregate"].asString().assert().isEqualTo("member")
        row["event_revisions"]["member_registered"].asInt().assert().isEqualTo(2)
        row["columns"].values().map { it["name"].asString() to it["type"].asString() }.assert()
            .isEqualTo(
                sinks().schemaOf(CatalogFixtures.MEMBER).expected
                    .first { it.name == "crm__member__state" }.all.map { it.name to it.type },
            )
        row.has("writer").assert().isFalse()
        row.has("written_at").assert().isFalse()
        statements.inserts.size.assert().isEqualTo(2)
    }

    @Test
    fun `each check should append the rows again only when they changed`(): Unit = runTest {
        val schema = sinks().schemaOf(CatalogFixtures.MEMBER)
        var now = 0L
        val sink = ClickHouseSink(
            schema,
            statements,
            Ddl.VALIDATE,
            catalog = { sinks().catalogOf(CatalogFixtures.MEMBER) },
            recheckEvery = 1.milliseconds,
            clock = {
                now += 10
                now
            },
        )
        statements.create(schema)
        statements.comments["default.crm__member__state_flat"] =
            "${ClickHouseSinkSchema.FORMAT_COMMENT} ${FlatLineage(listOf(schema.flatFingerprint)).comment}"
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 2)))
        statements.catalog.size.assert().isEqualTo(1)
        // The flat view replaced by another writer: another uuid, so another row.
        statements.uuids["default.crm__member__state_flat"] = "00000000-0000-0000-0000-000000000001"
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 3)))
        statements.catalog.size.assert().isEqualTo(2)
    }

    @Test
    fun `with ddl none the rows should be appended for the tables whose uuid is readable`(): Unit = runTest {
        val sink = sinks(ClickHouseSinkOptions(ddl = Ddl.NONE)).sinkOf("crm", "member")
        statements.tables["default.crm__member__state"] = ClickHouseSinkSchema.STATE_COLUMNS
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
        statements.executed.assert().isEmpty()
        statements.catalog.single().second.trimEnd().lines().size.assert().isEqualTo(1)
    }

    @Test
    fun `a failed catalog write should never fail the sink's writes`(): Unit = runTest {
        val sink = sinks().sinkOf("crm", "member")
        statements.create(sink.schema)
        statements.failCatalog = IllegalStateException("no INSERT on wow_catalog")
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
        statements.inserts.size.assert().isEqualTo(1)
        statements.catalog.assert().isEmpty()
    }

    @Test
    fun `with ddl none a catalog write that failed is tried again by the next write (#8737)`(): Unit = runTest {
        val sink = sinks(ClickHouseSinkOptions(ddl = Ddl.NONE)).sinkOf("crm", "member")
        statements.tables["default.crm__member__state"] = ClickHouseSinkSchema.STATE_COLUMNS

        // wow_catalog is not there yet: the catalog write fails, and the record's write goes on.
        statements.failCatalog = IllegalStateException("no INSERT on wow_catalog")
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
        statements.inserts.size.assert().isEqualTo(1)
        statements.catalog.assert().isEmpty()

        // The operator created wow_catalog: the next write retries and records the rows.
        statements.failCatalog = null
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 2)))
        statements.catalog.size.assert().isEqualTo(1)

        // Once written, a further write does not append again even if wow_catalog later fails.
        statements.failCatalog = IllegalStateException("later failure ignored")
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 3)))
        statements.catalog.size.assert().isEqualTo(1)
    }

    @Test
    fun `with ddl validate a catalog write that failed is tried again at the next check (#8737)`(): Unit = runTest {
        var now = 0L
        val schema = sinks().schemaOf(CatalogFixtures.MEMBER)
        val sink = ClickHouseSink(
            schema,
            statements,
            Ddl.VALIDATE,
            catalog = { sinks().catalogOf(CatalogFixtures.MEMBER) },
            recheckEvery = 1.milliseconds,
            clock = {
                now += 10
                now
            },
        )
        statements.create(schema)
        statements.comments["default.crm__member__state_flat"] =
            "${ClickHouseSinkSchema.FORMAT_COMMENT} ${FlatLineage(listOf(schema.flatFingerprint)).comment}"

        statements.failCatalog = IllegalStateException("no INSERT on wow_catalog")
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
        statements.inserts.size.assert().isEqualTo(1)
        statements.catalog.assert().isEmpty()

        statements.failCatalog = null
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 2)))
        statements.catalog.size.assert().isEqualTo(1)
    }

    @Test
    fun `with ddl none an empty catalog completes once without retrying (#8737)`(): Unit = runTest {
        var evaluated = 0
        val schema = sinks().schemaOf(CatalogFixtures.MEMBER)
        val sink = ClickHouseSink(
            schema,
            statements,
            Ddl.NONE,
            catalog = {
                evaluated++
                emptyList()
            },
        )
        sink.prepare()
        sink.prepare()
        evaluated.assert().isEqualTo(1)
        statements.catalog.assert().isEmpty()
    }

    @Test
    fun `with ddl none concurrent prepare calls describe wow_catalog only once (#8737)`(): Unit = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var catalogInserts = 0
        val blocking = object : ClickHouseStatements by statements {
            override suspend fun insert(table: String, token: String, write: (java.io.OutputStream) -> Unit) {
                catalogInserts++
                entered.complete(Unit)
                release.await()
                statements.insert(table, token, write)
            }
        }
        statements.tables["default.crm__member__state"] = ClickHouseSinkSchema.STATE_COLUMNS
        val sink = ClickHouseSinks(blocking, CatalogFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.NONE))
            .sinkOf("crm", "member")
        val first = launch { sink.prepare() }
        entered.await()
        val second = launch { sink.prepare() }
        yield()
        release.complete(Unit)
        first.join()
        second.join()
        catalogInserts.assert().isEqualTo(1)
        statements.catalog.size.assert().isEqualTo(1)
    }

    @Test
    fun `cancellation during describe should propagate without advancing readiness state (#8344)`(): Unit = runTest {
        // Under ddl=none, cancelling describe() must not mark catalogTried so the next prepare() retries.
        val noneSink = sinks(ClickHouseSinkOptions(ddl = Ddl.NONE)).sinkOf("crm", "member")
        statements.tables["default.crm__member__state"] = ClickHouseSinkSchema.STATE_COLUMNS
        statements.failCatalog = CancellationException("cancelled")
        assertThrows<CancellationException> { noneSink.prepare() }
        statements.catalog.assert().isEmpty()
        statements.failCatalog = null
        noneSink.prepare()
        statements.catalog.size.assert().isEqualTo(1)

        // Under ddl=auto, cancelling describe() must not set checkedAt so the next prepare() runs again.
        val autoSink = sinks().sinkOf("crm", "member")
        statements.create(autoSink.schema)
        statements.catalog.clear()
        statements.failCatalog = CancellationException("cancelled")
        assertThrows<CancellationException> { autoSink.prepare() }
        statements.catalog.assert().isEmpty()
        statements.failCatalog = null
        autoSink.prepare()
        statements.catalog.size.assert().isEqualTo(1)
    }

    @Test
    fun `no table readable should append nothing`(): Unit = runTest {
        sinks(ClickHouseSinkOptions(ddl = Ddl.NONE)).sinkOf("crm", "member")
            .write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
        statements.catalog.assert().isEmpty()
        statements.inserts.size.assert().isEqualTo(1)
    }

    @Test
    fun `the catalog table should be a ReplacingMergeTree by written_at, its writer the inserting account`() {
        val ddl = ClickHouseCatalog.ddl("analytics")
        ddl.assert().startsWith("CREATE TABLE IF NOT EXISTS `analytics`.`wow_catalog`")
            .contains("`writer` String MATERIALIZED currentUser()")
            .contains("CONSTRAINT ${ClickHouseCatalog.WRITER_CONSTRAINT} CHECK writer = currentUser()")
            .contains("`table_uuid` UUID")
            .contains("`access` LowCardinality(String)")
            .endsWith("ENGINE = ReplacingMergeTree(written_at)\nORDER BY (`database`, `table`, fingerprint, writer)")
        ClickHouseCatalog.columnsHash(listOf(ClickHouseColumn("id", "String"))).assert()
            .isEqualTo(ClickHouseCatalog.sha256("id String"))
    }

    @Test
    fun `ADDITIVE_COLUMNS should be empty in 10_0_0 while addColumns stays ready for later format-1 additions`() {
        ClickHouseCatalog.ADDITIVE_COLUMNS.assert().isEmpty()
        ClickHouseCatalog.lacking(emptyList(), ClickHouseCatalog.ADDITIVE_COLUMNS).assert().isEmpty()
        ClickHouseCatalog.COLUMNS.map { it.name }.assert().contains(
            ClickHouseCatalog.DECLARED_PATHS,
            ClickHouseCatalog.ACCESS_ATTRIBUTES,
            ClickHouseCatalog.ACCESS_POLICY_MODE,
            ClickHouseCatalog.ACCESS_POLICY_DIGEST,
            ClickHouseCatalog.ACCESS_POLICY_RULE,
        )

        val futureColumn = ClickHouseColumn("future_note", "String")
        ClickHouseCatalog.addColumns("analytics", listOf(futureColumn)).assert().containsExactly(
            "ALTER TABLE `analytics`.`wow_catalog` ADD COLUMN IF NOT EXISTS `future_note` String",
        )
        val engine = ClickHouseEngine(
            engine = "ReplacingMergeTree",
            version = "written_at",
            sortingKey = "database, table, fingerprint, writer",
            partitionKey = "",
            ttl = null,
            table = "`analytics`.`wow_catalog_local`",
            cluster = "prod_cluster",
        )
        ClickHouseCatalog.addColumns("analytics", listOf(futureColumn), engine).assert().containsExactly(
            "ALTER TABLE `analytics`.`wow_catalog_local` ON CLUSTER prod_cluster " +
                "ADD COLUMN IF NOT EXISTS `future_note` String",
            "ALTER TABLE `analytics`.`wow_catalog` ON CLUSTER prod_cluster " +
                "ADD COLUMN IF NOT EXISTS `future_note` String",
        )
        ClickHouseCatalog.addColumns("analytics", emptyList(), engine).assert().isEmpty()
    }

    @Test
    fun `sinkOf should reuse instances per aggregate type`(): Unit = runTest {
        val sinks = ClickHouseSinks(statements, CatalogFixtures.MANIFEST, ClickHouseSinkOptions())
        val first = sinks.sinkOf("crm", "member")
        val second = sinks.sinkOf("crm", "member")
        (first === second).assert().isTrue()
        statements.create(first.schema)
        first.write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
        statements.inserts.size.assert().isEqualTo(1)
    }

    @Test
    fun `a wow_catalog missing columns under validate should report them with ALTER SQL and recover via retryPreparation`(): Unit =
        runTest {
            val schema = sinks(ClickHouseSinkOptions(ddl = Ddl.VALIDATE)).schemaOf(CatalogFixtures.MEMBER)
            statements.create(schema)
            statements.comments["default.crm__member__state_flat"] =
                "${ClickHouseSinkSchema.FORMAT_COMMENT} ${FlatLineage(listOf(schema.flatFingerprint)).comment}"
            statements.tables["default.${ClickHouseCatalog.TABLE}"] = ClickHouseCatalog.COLUMNS.filterNot {
                it.name == ClickHouseCatalog.ACCESS_POLICY_RULE
            }
            statements.failCatalog = IllegalStateException("Unknown field: access_policy_rule")

            var catalogAttempts = 0
            val counting = object : ClickHouseStatements by statements {
                override suspend fun insert(table: String, token: String, write: (java.io.OutputStream) -> Unit) {
                    if (table.endsWith("`${ClickHouseCatalog.TABLE}`")) {
                        catalogAttempts++
                    }
                    statements.insert(table, token, write)
                }
            }
            val sink = ClickHouseSinks(counting, CatalogFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.VALIDATE))
                .sinkOf("crm", "member")
            val warnings = captureWarnings {
                sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
                // A second write within the recheck interval must not re-attempt catalog writes.
                sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 2)))
            }

            statements.inserts.size.assert().isEqualTo(2)
            catalogAttempts.assert().isEqualTo(1)
            sink.prepared.assert().isFalse()
            @Suppress("UNCHECKED_CAST")
            val catalogDetail = sink.preparationIssues()[ClickHouseCatalogWriter.CATALOG] as Map<String, Any?>
            catalogDetail["database"].assert().isEqualTo("default")
            @Suppress("UNCHECKED_CAST")
            (catalogDetail["tables"] as List<String>).assert().containsExactly(
                "crm__member__state_events",
                "crm__member__state",
                "crm__member__events",
                "crm__member__state_flat",
            )
            @Suppress("UNCHECKED_CAST")
            (catalogDetail["missingColumns"] as List<String>).assert().containsExactly(
                ClickHouseCatalog.ACCESS_POLICY_RULE,
            )
            catalogDetail.assert().doesNotContainKey("error")
            warnings.single { "lacks access_policy_rule" in it }.assert()
                .contains("ALTER TABLE `default`.`wow_catalog` ADD COLUMN IF NOT EXISTS `access_policy_rule` String")

            // Once the operator adds the column, retryPreparation writes the rows without needing a new commit.
            statements.tables["default.${ClickHouseCatalog.TABLE}"] = ClickHouseCatalog.COLUMNS
            statements.failCatalog = null
            sink.retryPreparation()
            sink.prepared.assert().isTrue()
            sink.preparationIssues().assert().isEmpty()
            statements.catalog.size.assert().isEqualTo(1)
        }

    @Test
    fun `a catalog failure without missing columns reports exception class only and UNKNOWN_TABLE stays healthy`(): Unit =
        runTest {
            val sink = sinks(ClickHouseSinkOptions(ddl = Ddl.VALIDATE)).sinkOf("crm", "member")
            statements.create(sink.schema)
            statements.comments["default.crm__member__state_flat"] =
                "${ClickHouseSinkSchema.FORMAT_COMMENT} ${FlatLineage(listOf(sink.schema.flatFingerprint)).comment}"
            statements.tables["default.${ClickHouseCatalog.TABLE}"] = ClickHouseCatalog.COLUMNS
            statements.failCatalog = IllegalStateException("secret failure detail")

            sink.prepare()
            sink.prepared.assert().isFalse()
            @Suppress("UNCHECKED_CAST")
            val detail = sink.preparationIssues()[ClickHouseCatalogWriter.CATALOG] as Map<String, Any?>
            detail["error"].assert().isEqualTo(IllegalStateException::class.java.name)
            detail.values.toString().assert().doesNotContain("secret failure detail")

            // UNKNOWN_TABLE (code 60) means no wow_catalog exists in this database: settled and healthy.
            statements.failCatalog =
                ServerException(ClickHouseFailures.UNKNOWN_TABLE_CODE, "Table does not exist", 404, "q-1")
            sink.retryPreparation()
            sink.prepared.assert().isTrue()
            sink.preparationIssues().assert().isEmpty()
        }

    @Test
    fun `unreadable table UUIDs leave those tables reported in preparationIssues until readable`(): Unit = runTest {
        var snapshotReads = 0
        val tracked = object : ClickHouseStatements by statements {
            override suspend fun snapshot(database: String, names: Collection<String>): TableMetadataSnapshot {
                snapshotReads++
                return statements.snapshot(database, names)
            }
        }
        val sink = ClickHouseSinks(tracked, CatalogFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.NONE))
            .sinkOf("crm", "member")
        statements.tables["default.crm__member__state"] = ClickHouseSinkSchema.STATE_COLUMNS

        val firstWarnings = captureWarnings { sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER))) }
        firstWarnings.size.assert().isEqualTo(1)
        val readsAfterFirstWrite = snapshotReads
        readsAfterFirstWrite.assert().isGreaterThan(0)
        sink.prepared.assert().isFalse()
        @Suppress("UNCHECKED_CAST")
        val detail = sink.preparationIssues()[ClickHouseCatalogWriter.CATALOG] as Map<String, Any?>
        detail["reason"].assert().isEqualTo(ClickHouseCatalogWriter.UUID_UNREADABLE)
        @Suppress("UNCHECKED_CAST")
        (detail["tables"] as List<String>).assert().containsExactly(
            "crm__member__state_events",
            "crm__member__events",
            "crm__member__state_flat",
        )

        // A second write under ddl=none must not re-query UUIDs on the write path; only retryPreparation() retries.
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 2)))
        snapshotReads.assert().isEqualTo(readsAfterFirstWrite)

        // Retrying with the same unreadable UUIDs emits no duplicate warning.
        val repeatWarnings = captureWarnings {
            sink.retryPreparation()
            sink.retryPreparation()
        }
        repeatWarnings.assert().isEmpty()
        snapshotReads.assert().isGreaterThan(readsAfterFirstWrite)

        statements.create(sink.schema)
        sink.retryPreparation()
        sink.prepared.assert().isTrue()
        sink.preparationIssues().assert().isEmpty()
    }

    @Test
    fun `repeated failing catalog retries and ALTERs dedupe across changing queryIds and re-fire after recovery`(): Unit =
        runTest {
            var attempt = 0
            var failCode: Int? = 497
            val tracked = object : ClickHouseStatements by statements {
                override suspend fun insert(table: String, token: String, write: (java.io.OutputStream) -> Unit) {
                    if (table.endsWith("`${ClickHouseCatalog.TABLE}`")) {
                        failCode?.let { code ->
                            val q = "q-${++attempt}"
                            throw ServerException(code, "Access denied (queryId=$q)", 403, q)
                        }
                    }
                    statements.insert(table, token, write)
                }

                override suspend fun execute(sql: String) {
                    if (sql.startsWith("ALTER TABLE")) {
                        failCode?.let { code ->
                            val q = "q-${++attempt}"
                            throw ServerException(code, "Access denied (queryId=$q)", 403, q)
                        }
                    }
                    statements.execute(sql)
                }
            }
            val sink = ClickHouseSinks(tracked, CatalogFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.VALIDATE))
                .sinkOf("crm", "member")
            statements.create(sink.schema)
            statements.tables["default.${ClickHouseCatalog.TABLE}"] = ClickHouseCatalog.COLUMNS

            // Same ServerException class & code with a different per-query UUID each retry logs only once.
            captureWarnings {
                sink.prepare()
                sink.retryPreparation()
                sink.retryPreparation()
            }.size.assert().isEqualTo(1)

            // A different ClickHouse error code logs again once.
            failCode = 16
            captureWarnings {
                sink.retryPreparation()
                sink.retryPreparation()
            }.size.assert().isEqualTo(1)

            // Repeated failing ALTERs dedupe across changing queryIds, and recovery clears both warning keys.
            val aggregate = CatalogFixtures.MANIFEST.contexts.single().aggregates.first()
            val future = listOf(ClickHouseColumn("future_col", "String"))
            val writer = ClickHouseCatalogWriter(
                sink.schema,
                tracked,
                { CatalogEntries.of(CatalogFixtures.MANIFEST, aggregate, sink.schema) },
                "inst-1",
                additiveCatalogColumns = future,
            )
            captureWarnings {
                writer.addMissingColumns()
                writer.addMissingColumns()
            }.size.assert().isEqualTo(1)
            failCode = 497
            captureWarnings {
                writer.describe()
                writer.describe()
            }.size.assert().isEqualTo(1)
            failCode = null
            writer.addMissingColumns()
            writer.describe().assert().isTrue()
            statements.uuids["default.crm__member__state_flat"] = "00000000-0000-0000-0000-000000000010"
            failCode = 497
            captureWarnings {
                writer.addMissingColumns()
                writer.describe()
            }.size.assert().isEqualTo(2)
        }

    private suspend fun captureWarnings(block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger("me.ahoo.wow.clickhouse.sink") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }
}

/** A member aggregate whose schemas mark sensitive values and references, for the catalog's tests. */
object CatalogFixtures {
    val MEMBER = AggregateType("crm", "member")
    val STORE = AggregateType("crm", "store")

    private val SENSITIVE_DISPLAY = mapOf("level" to "display")
    private val SENSITIVE_CONFIDENTIAL = mapOf("level" to "confidential")

    val MANIFEST = Manifest(
        service = ServiceInfo("crm-service"),
        contexts = listOf(
            ContextManifest(
                name = MEMBER.context,
                aggregates = listOf(
                    AggregateManifest(
                        MEMBER.name,
                        state = StateManifest("#/\$defs/MemberState"),
                        events = listOf(
                            EventManifest("member_registered", revision = 2, schema = "#/\$defs/MemberRegistered"),
                        ),
                    ),
                    AggregateManifest(
                        STORE.name,
                        state = StateManifest("#/\$defs/StoreState"),
                        ownership = Ownership.TENANT,
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "MemberState" to mapOf(
                "type" to "object",
                "properties" to linkedMapOf(
                    "phone" to mapOf(
                        "type" to "string",
                        "x-wow-sensitive" to SENSITIVE_DISPLAY,
                        "x-wow-mask" to linkedMapOf("keepPrefix" to 3, "keepSuffix" to 4),
                    ),
                    "referrerId" to mapOf("type" to "string", "x-wow-reference" to mapOf("aggregate" to "member")),
                    "storeId" to mapOf(
                        "type" to "string",
                        "x-wow-reference" to mapOf("aggregate" to "store", "context" to "shop"),
                    ),
                    "address" to mapOf("\$ref" to "#/\$defs/Address"),
                    "cards" to mapOf(
                        "type" to "object",
                        "additionalProperties" to mapOf("type" to "string", "x-wow-sensitive" to SENSITIVE_CONFIDENTIAL),
                    ),
                    "notes" to mapOf(
                        "type" to "array",
                        "items" to mapOf("anyOf" to listOf(mapOf("type" to "string", "x-wow-sensitive" to SENSITIVE_DISPLAY))),
                    ),
                    "self" to mapOf("\$ref" to "#/\$defs/MemberState"),
                ),
            ),
            "Address" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "street" to mapOf(
                        "allOf" to listOf(mapOf("\$ref" to "#/\$defs/Street")),
                        "x-wow-sensitive" to SENSITIVE_DISPLAY,
                    ),
                ),
            ),
            "Street" to mapOf("type" to "string", "x-wow-sensitive" to SENSITIVE_CONFIDENTIAL),
            "MemberRegistered" to mapOf(
                "type" to "object",
                "properties" to mapOf("phone" to mapOf("type" to "string", "x-wow-sensitive" to SENSITIVE_DISPLAY)),
            ),
            "StoreState" to mapOf("type" to "object", "properties" to mapOf("name" to mapOf("type" to "string"))),
        ),
    )
}
