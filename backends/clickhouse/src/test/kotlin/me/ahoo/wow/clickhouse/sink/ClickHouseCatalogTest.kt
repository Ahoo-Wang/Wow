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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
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
import me.ahoo.wow.spi.StorageUnavailableException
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
        stateTable.computed.assert().isNotEmpty()

        val events = entries.getValue("events")
        // A schedule's command, whole: any command may be scheduled, another context's too (#7433).
        events.sensitive.assert().containsExactly(
            CatalogSensitive("body.phone", "display", "", "member_registered", 2),
            CatalogSensitive("body.command", "confidential", "", "wow.schedule.ScheduleSet", 1),
        )
        events.columnsHash.assert().isEqualTo(ClickHouseCatalog.columnsHash(ClickHouseSinkSchema.EVENT_COLUMNS))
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
            override suspend fun insert(table: String, body: ByteArray, token: String) {
                catalogInserts++
                entered.complete(Unit)
                release.await()
                statements.insert(table, body, token)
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
            .contains("`table_uuid` UUID")
            .contains("`access` LowCardinality(String)")
            .endsWith("ENGINE = ReplacingMergeTree(written_at)\nORDER BY (`database`, `table`, fingerprint, writer)")
        ClickHouseCatalog.columnsHash(listOf(ClickHouseColumn("id", "String"))).assert()
            .isEqualTo(ClickHouseCatalog.sha256("id String"))
    }

    @Test
    fun `a wow_catalog whose key lacks the writer is warned of once a node, with what to do about it`(): Unit = runTest {
        val key = "database, table, fingerprint"
        ClickHouseCatalog.keyWarningOf("analytics", engineOf("$key, writer")).assert().isNull()
        val quoted = engineOf("`database`, `table`, fingerprint, `writer`")
        ClickHouseCatalog.keyWarningOf("analytics", quoted).assert().isNull()
        ClickHouseCatalog.keyWarningOf("analytics", engineOf(key).copy(engine = "View")).assert().isNull()
        ClickHouseCatalog.keyWarningOf("analytics", engineOf(key)).assert()
            .contains("analytics.wow_catalog is ordered by ($key)")
            .contains("let the services' accounts alone insert into it")

        val guard = Guard(ClickHouseCatalog.ddl("default"), key)
        val sinks = ClickHouseSinks(guard, CatalogFixtures.MANIFEST, ClickHouseSinkOptions())
        listOf(CatalogFixtures.MEMBER, CatalogFixtures.STORE).forEach { statements.create(sinks.schemaOf(it)) }
        // A look that fails never fails the Sink, and is taken again by the next one.
        guard.failure = IllegalStateException("system.tables is not readable")
        val warnings = warningsOf {
            sinks.sinkOf("crm", "member").prepare()
            guard.failure = null
            sinks.sinkOf("crm", "store").prepare()
            ClickHouseSink(sinks.schemaOf(CatalogFixtures.MEMBER), guard).prepare()
        }
        // One of the node's two sinks says it, and the sink of another node.
        warnings.count { "is ordered by ($key)" in it }.assert().isEqualTo(2)
        guard.altered.assert().isEqualTo(0)
    }

    @Test
    fun `auto adds the constraint on a row's writer once a node, validate only says to`(): Unit = runTest {
        val statement = "ALTER TABLE `default`.`wow_catalog` ADD CONSTRAINT IF NOT EXISTS writer_is_the_account " +
            "CHECK writer = currentUser()"
        val engine = engineOf("writer")
        ClickHouseCatalog.addWriterConstraint("default", engine).assert().isEqualTo(statement)
        ClickHouseCatalog.addWriterConstraint("default", engine.copy(table = "`l`.`catalog`", cluster = "c")).assert()
            .startsWith("ALTER TABLE `l`.`catalog` ON CLUSTER c ADD CONSTRAINT IF NOT EXISTS writer_is_the_account ")

        val schema = sinks().schemaOf(CatalogFixtures.MEMBER)
        statements.create(schema)
        suspend fun prepared(guard: Guard, ddl: Ddl, times: Int = 1): Pair<Int, List<String>> {
            val sink = ClickHouseSink(schema, guard, ddl, recheckEvery = 1.milliseconds, clock = ticking())
            val warnings = warningsOf { repeat(times) { sink.prepare() } }
            return guard.altered to warnings.filter { "Run: $statement" in it }
        }
        val full = ClickHouseCatalog.ddl("default")
        val bare = full.replace(Regex(",\n +CONSTRAINT .*"), "")
        prepared(Guard(bare), Ddl.AUTO, times = 2).assert().isEqualTo(1 to emptyList<String>())
        prepared(Guard(full), Ddl.AUTO).assert().isEqualTo(0 to emptyList<String>())
        // Not the Sink's: an operator's table of that name, or one whose writer is a plain column, is left alone.
        prepared(Guard("CREATE TABLE default.wow_catalog (`id` String, `writer` String)"), Ddl.AUTO).assert()
            .isEqualTo(0 to emptyList<String>())
        prepared(Guard(bare.replace(" MATERIALIZED currentUser()", "")), Ddl.AUTO).assert()
            .isEqualTo(0 to emptyList<String>())
        prepared(Guard(bare), Ddl.VALIDATE, times = 2).let { (altered, said) ->
            altered.assert().isEqualTo(0)
            said.assert().hasSize(1)
        }
        // An account that may not add it goes on, told once; a store that is away for a moment is asked again.
        prepared(Guard(bare, failAlter = IllegalStateException("Not enough privileges")), Ddl.AUTO, times = 2)
            .let { (altered, said) ->
                altered.assert().isEqualTo(1)
                said.assert().hasSize(1)
            }
        prepared(Guard(bare, failAlter = StorageUnavailableException("away")), Ddl.AUTO, times = 2).assert()
            .isEqualTo(2 to emptyList<String>())
    }

    @Test
    fun `a check cancelled while it adds the constraint ends as cancelled, and the next one adds it`(): Unit = runTest {
        val schema = sinks().schemaOf(CatalogFixtures.MEMBER)
        statements.create(schema)
        val bare = ClickHouseCatalog.ddl("default").replace(Regex(",\n +CONSTRAINT .*"), "")
        val guard = Guard(bare, failAlter = CancellationException("the node stops"))
        val sink = ClickHouseSink(schema, guard)
        repeat(2) { assertThrows<CancellationException> { sink.prepare() } }
        guard.altered.assert().isEqualTo(2)
    }

    private fun engineOf(sortingKey: String) =
        ClickHouseEngine("ReplacingMergeTree", "written_at", sortingKey, partitionKey = "", ttl = null)

    private fun ticking(): () -> Long {
        var now = 0L
        return { now.also { now += 10 } }
    }

    private suspend fun warningsOf(block: suspend () -> Unit): List<String> {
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

    /** A database whose `wow_catalog` stands as [definition] says, ordered by [key]. */
    private inner class Guard(
        private val definition: String,
        private val key: String = "database, `table`, fingerprint, writer",
        private val failAlter: Exception? = null,
    ) : ClickHouseStatements by statements {
        var altered = 0
        var failure: Exception? = null

        override suspend fun engine(database: String, name: String): ClickHouseEngine? =
            if (name == ClickHouseCatalog.TABLE) engineOf(key) else statements.engine(database, name)

        override suspend fun definition(database: String, name: String): String {
            failure?.let { throw it }
            return definition
        }

        override suspend fun execute(sql: String) {
            if ("CONSTRAINT IF NOT EXISTS" in sql) {
                altered++
                failAlter?.let { throw it }
            }
            statements.execute(sql)
        }
    }

    @Test
    fun `prepare should add missing additive wow_catalog columns on upgrade and stay idempotent (#9607)`(): Unit =
        runTest {
            val legacyColumns = ClickHouseCatalog.COLUMNS.filterNot {
                it.name in setOf(
                    ClickHouseCatalog.ACCESS_ATTRIBUTES,
                    ClickHouseCatalog.ACCESS_POLICY_MODE,
                    ClickHouseCatalog.ACCESS_POLICY_DIGEST,
                    ClickHouseCatalog.ACCESS_POLICY_RULE,
                )
            } + ClickHouseColumn("operator_note", "String")
            statements.tables["default.${ClickHouseCatalog.TABLE}"] = legacyColumns

            val sink = sinks().sinkOf("crm", "member")
            statements.create(sink.schema)
            sink.prepare()

            val alters = statements.executed.filter { it.startsWith("ALTER TABLE `default`.`wow_catalog`") }
            alters.assert().containsExactly(
                "ALTER TABLE `default`.`wow_catalog` ADD COLUMN IF NOT EXISTS `access_attributes` Array(Tuple(name String, type String, multiple Bool))",
                "ALTER TABLE `default`.`wow_catalog` ADD COLUMN IF NOT EXISTS `access_policy_mode` LowCardinality(String)",
                "ALTER TABLE `default`.`wow_catalog` ADD COLUMN IF NOT EXISTS `access_policy_digest` String",
                "ALTER TABLE `default`.`wow_catalog` ADD COLUMN IF NOT EXISTS `access_policy_rule` String",
            )
            // Custom operator columns are never altered or dropped.
            statements.executed.none { it.contains("operator_note") }.assert().isTrue()

            // Simulate ClickHouse having applied the additive columns and verify a second prepare emits no ALTER.
            statements.tables["default.${ClickHouseCatalog.TABLE}"] =
                ClickHouseCatalog.COLUMNS + ClickHouseColumn("operator_note", "String")
            statements.executed.clear()
            sinks().sinkOf("crm", "member").prepare()
            statements.executed.filter { it.startsWith("ALTER TABLE `default`.`wow_catalog`") }.assert().isEmpty()
        }

    @Test
    fun `addColumns should include ON CLUSTER for Distributed wow_catalog and leave foreign tables untouched (#9607)`(): Unit =
        runTest {
            val engine = ClickHouseEngine(
                engine = "ReplacingMergeTree",
                version = "written_at",
                sortingKey = "database, table, fingerprint",
                partitionKey = "",
                ttl = null,
                table = "`analytics`.`wow_catalog_local`",
                cluster = "prod_cluster",
            )
            val missing = ClickHouseCatalog.lacking(
                ClickHouseCatalog.COLUMNS.filterNot { it.name == ClickHouseCatalog.ACCESS_ATTRIBUTES },
            )
            ClickHouseCatalog.addColumns("analytics", missing, engine).assert().containsExactly(
                "ALTER TABLE `analytics`.`wow_catalog_local` ON CLUSTER prod_cluster " +
                    "ADD COLUMN IF NOT EXISTS `access_attributes` Array(Tuple(name String, type String, multiple Bool))",
                "ALTER TABLE `analytics`.`wow_catalog` ON CLUSTER prod_cluster " +
                    "ADD COLUMN IF NOT EXISTS `access_attributes` Array(Tuple(name String, type String, multiple Bool))",
            )
            ClickHouseCatalog.addColumns("analytics", emptyList(), engine).assert().isEmpty()

            // A foreign table named wow_catalog without format/fingerprint columns is never altered.
            statements.tables["default.${ClickHouseCatalog.TABLE}"] = listOf(ClickHouseColumn("id", "String"))
            val sink = sinks().sinkOf("crm", "member")
            statements.create(sink.schema)
            sink.prepare()
            statements.executed.filter { it.startsWith("ALTER TABLE") && it.contains("wow_catalog") }.assert().isEmpty()
        }

    @Test
    fun `a failed wow_catalog ALTER should warn without failing sink writes and sinkOf should reuse instances`(): Unit =
        runTest {
            val legacy = ClickHouseCatalog.COLUMNS.filterNot { it.name == ClickHouseCatalog.ACCESS_ATTRIBUTES }
            statements.tables["default.${ClickHouseCatalog.TABLE}"] = legacy
            val failingAlter = object : ClickHouseStatements by statements {
                override suspend fun execute(sql: String) {
                    if (sql.startsWith("ALTER TABLE `default`.`wow_catalog`")) {
                        throw IllegalStateException("no ALTER privilege on wow_catalog")
                    }
                    statements.execute(sql)
                }
            }
            val sinks = ClickHouseSinks(failingAlter, CatalogFixtures.MANIFEST, ClickHouseSinkOptions())
            val first = sinks.sinkOf("crm", "member")
            val second = sinks.sinkOf("crm", "member")
            (first === second).assert().isTrue()
            statements.create(first.schema)
            first.write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
            statements.inserts.size.assert().isEqualTo(1)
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
