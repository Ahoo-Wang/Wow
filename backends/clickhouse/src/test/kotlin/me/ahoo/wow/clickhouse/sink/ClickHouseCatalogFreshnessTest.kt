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

import com.clickhouse.client.api.ServerException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.SocketTimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies startup freshness probing in [ClickHouseCatalogWriter] (#10719): fresh identical rows written by
 * `currentUser()` skip redundant startup inserts and schedule refresh at `catalogRefreshEvery - maxAge`, while
 * rollbacks, stale or mismatched rows, and `INSERT`-only accounts (`ACCESS_DENIED`) still insert cleanly.
 */
class ClickHouseCatalogFreshnessTest {
    private val delegate = RecordingStatements()
    private val schema = ClickHouseSinks(delegate, CatalogFixtures.MANIFEST).schemaOf(CatalogFixtures.MEMBER)
    private val entries = ClickHouseSinks(delegate, CatalogFixtures.MANIFEST).catalogOf(CatalogFixtures.MEMBER)

    private class ProbeStatements(
        val delegate: RecordingStatements,
        var handler: (String, Collection<String>) -> List<CatalogRowFreshness>,
    ) : ClickHouseStatements by delegate {
        var probeCalls = 0

        override suspend fun catalogFreshness(
            database: String,
            tables: Collection<String>,
        ): List<CatalogRowFreshness> {
            probeCalls++
            return handler(database, tables)
        }
    }

    private fun seedTables() {
        delegate.create(schema)
        delegate.comments["default.${schema.stateFlat}"] =
            "${ClickHouseSinkSchema.FORMAT_COMMENT} ${FlatLineage(listOf(schema.flatFingerprint)).comment}"
    }

    private fun freshRows(
        ages: List<Long> = listOf(10_000L, 300_000L, 50_000L, 120_000L),
        format: Long = ClickHouseCatalog.FORMAT.toLong(),
    ): List<CatalogRowFreshness> = entries.mapIndexed { idx, entry ->
        CatalogRowFreshness(
            table = entry.table,
            format = format,
            tableUuid = delegate.uuidOf(entry.table),
            fingerprint = entry.fingerprint,
            ageMs = ages[idx],
        )
    }

    private fun sinkOf(
        statements: ClickHouseStatements,
        ddl: Ddl = Ddl.VALIDATE,
        recheckEvery: Duration = 30.minutes,
        catalogRefreshEvery: Duration = 15.minutes,
        clock: () -> Long,
    ): ClickHouseSink = ClickHouseSink(
        schema = schema,
        statements = statements,
        ddl = ddl,
        catalog = { entries },
        recheckEvery = recheckEvery,
        catalogRefreshEvery = catalogRefreshEvery,
        clock = clock,
    )

    @Test
    fun `fresh matching rows skip startup insert and schedule next refresh at catalogRefreshEvery minus maxAge`(): Unit =
        runTest {
            seedTables()
            val probed = ProbeStatements(delegate) { _, _ -> freshRows() }
            var now = 1_000_000L
            val sink = sinkOf(probed, recheckEvery = 1.minutes, catalogRefreshEvery = 15.minutes) { now }

            // Startup sees fresh rows with maxAge = 300_000ms (5m): skips INSERT and stays prepared.
            sink.prepare()
            probed.probeCalls.assert().isEqualTo(1)
            delegate.catalog.assert().isEmpty()
            sink.prepared.assert().isTrue()
            sink.preparationIssues().assert().isEmpty()

            // Before 15m - 5m = 10m elapses (even when recheckEvery fires), no insert and no re-probe.
            now += 9.minutes.inWholeMilliseconds
            sink.prepare()
            probed.probeCalls.assert().isEqualTo(1)
            delegate.catalog.assert().isEmpty()

            // At exactly 10m after startup (oldest row age reaches 15m), refreshDue() triggers INSERT.
            now += 1.minutes.inWholeMilliseconds
            sink.prepare()
            probed.probeCalls.assert().isEqualTo(1)
            delegate.catalog.size.assert().isEqualTo(1)
            delegate.catalog.single().third.assert().startsWith("catalog:")

            // UUID change before the next refresh triggers an immediate insert even on a probe-seeded sink.
            val delegate2 = RecordingStatements().also {
                it.create(schema)
                it.comments["default.${schema.stateFlat}"] =
                    "${ClickHouseSinkSchema.FORMAT_COMMENT} ${FlatLineage(listOf(schema.flatFingerprint)).comment}"
            }
            val probed2 = ProbeStatements(delegate2) { _, _ -> freshRows() }
            var now2 = 0L
            val sink2 = sinkOf(probed2, recheckEvery = 1.minutes, catalogRefreshEvery = 15.minutes) { now2 }
            sink2.prepare()
            delegate2.catalog.assert().isEmpty()
            delegate2.uuids["default.${schema.stateFlat}"] = "00000000-0000-0000-0000-000000000099"
            now2 += 1.minutes.inWholeMilliseconds
            sink2.prepare()
            delegate2.catalog.size.assert().isEqualTo(1)
            probed2.probeCalls.assert().isEqualTo(1)
        }

    @Test
    fun `rollback where newer fingerprint exists or ties on the same millisecond forces startup insert`(): Unit =
        runTest {
            val base = freshRows(ages = listOf(10_000L, 20_000L, 15_000L, 12_000L))
            val newerOther = base[1].copy(fingerprint = "v2-newer-fingerprint", ageMs = 5_000L)
            val tiedOther = base[1].copy(fingerprint = "v2-tied-fingerprint", ageMs = base[1].ageMs)
            val olderOther = base[1].copy(fingerprint = "v0-older-fingerprint", ageMs = 50_000L)

            // Rollback: older F1 row + newer F2 row -> F2 has minAge, so forces INSERT.
            run {
                val localDelegate = seededDelegate()
                val probed = ProbeStatements(localDelegate) { _, _ -> base + newerOther }
                val sink = sinkOf(probed) { 1_000_000L }
                sink.prepare()
                probed.probeCalls.assert().isEqualTo(1)
                localDelegate.catalog.size.assert().isEqualTo(1)
                sink.prepared.assert().isTrue()
            }

            // Same-millisecond tie between F1 and F2 -> ambiguous winner, so forces INSERT.
            run {
                val localDelegate = seededDelegate()
                val probed = ProbeStatements(localDelegate) { _, _ -> base + tiedOther }
                val sink = sinkOf(probed) { 1_000_000L }
                sink.prepare()
                probed.probeCalls.assert().isEqualTo(1)
                localDelegate.catalog.size.assert().isEqualTo(1)
                sink.prepared.assert().isTrue()
            }

            // Older superseded F0 alongside strictly newer fresh F1 -> F1 is unambiguous latest, skips INSERT.
            run {
                val localDelegate = seededDelegate()
                val probed = ProbeStatements(localDelegate) { _, _ -> base + olderOther }
                val sink = sinkOf(probed) { 1_000_000L }
                sink.prepare()
                probed.probeCalls.assert().isEqualTo(1)
                localDelegate.catalog.assert().isEmpty()
                sink.prepared.assert().isTrue()
            }
        }

    @Test
    fun `stale age, negative age, changed uuid, wrong format, or missing table forces startup insert`(): Unit =
        runTest {
            val refreshMs = 15.minutes.inWholeMilliseconds
            val cases: List<Pair<String, List<CatalogRowFreshness>>> = listOf(
                "stale boundary" to freshRows(ages = listOf(10L, refreshMs, 20L, 30L)),
                "negative age" to freshRows(ages = listOf(10L, -1L, 20L, 30L)),
                "changed uuid" to freshRows().mapIndexed { idx, row ->
                    if (idx == 3) row.copy(tableUuid = "00000000-0000-0000-0000-000000000042") else row
                },
                "wrong format" to freshRows(format = 2L),
                "missing table" to freshRows().dropLast(1),
            )
            cases.forEach { (label, rows) ->
                val localDelegate = RecordingStatements().also {
                    it.create(schema)
                    it.comments["default.${schema.stateFlat}"] =
                        "${ClickHouseSinkSchema.FORMAT_COMMENT} ${FlatLineage(listOf(schema.flatFingerprint)).comment}"
                }
                val probed = ProbeStatements(localDelegate) { _, _ -> rows }
                val sink = sinkOf(probed) { 1_000_000L }

                sink.prepare()
                probed.probeCalls.assert().describedAs(label).isEqualTo(1)
                localDelegate.catalog.size.assert().describedAs(label).isEqualTo(1)
                sink.prepared.assert().describedAs(label).isTrue()
            }
        }

    @Test
    fun `insert-only account with ACCESS_DENIED on select falls back to insert cleanly and stays healthy`(): Unit =
        runTest {
            listOf(Ddl.NONE, Ddl.VALIDATE).forEach { ddl ->
                val localDelegate = RecordingStatements().also {
                    it.create(schema)
                    it.comments["default.${schema.stateFlat}"] =
                        "${ClickHouseSinkSchema.FORMAT_COMMENT} ${FlatLineage(listOf(schema.flatFingerprint)).comment}"
                }
                val probed = ProbeStatements(localDelegate) { _, _ ->
                    throw ServerException(ClickHouseFailures.ACCESS_DENIED_CODE, "Not enough privileges", 403, "q-497")
                }
                val sink = sinkOf(probed, ddl = ddl) { 1_000_000L }

                sink.prepare()
                probed.probeCalls.assert().describedAs(ddl.name).isEqualTo(1)
                localDelegate.catalog.size.assert().describedAs(ddl.name).isEqualTo(1)
                sink.prepared.assert().describedAs(ddl.name).isTrue()
                sink.preparationIssues().assert().describedAs(ddl.name).isEmpty()
            }
        }

    @Test
    fun `probe handles UNKNOWN_TABLE, cancellation, and partial missing uuids cleanly`(): Unit = runTest {
        // UNKNOWN_TABLE (code 60) on probe settles without inserting or reporting an issue.
        run {
            val localDelegate = seededDelegate()
            val probed = ProbeStatements(localDelegate) { _, _ ->
                throw ServerException(ClickHouseFailures.UNKNOWN_TABLE_CODE, "Table does not exist", 404, "q-60")
            }
            val sink = sinkOf(probed) { 1_000_000L }
            sink.prepare()
            localDelegate.catalog.assert().isEmpty()
            sink.prepared.assert().isTrue()
            sink.preparationIssues().assert().isEmpty()
        }

        // CancellationException is rethrown rather than swallowed as a fallback.
        run {
            val probed = ProbeStatements(seededDelegate()) { _, _ ->
                throw CancellationException("stopped")
            }
            val sink = sinkOf(probed) { 1_000_000L }
            assertThrows<CancellationException> { sink.prepare() }
        }

        // Partial missing UUIDs (ddl = NONE) skips the freshness probe and inserts only readable tables.
        run {
            val localDelegate = RecordingStatements().apply {
                tables["default.crm__member__state"] = ClickHouseSinkSchema.STATE_COLUMNS
            }
            val probed = ProbeStatements(localDelegate) { _, _ ->
                error("probe should not run when some table uuids are missing")
            }
            val sink = sinkOf(probed, ddl = Ddl.NONE) { 1_000_000L }
            sink.prepare()
            probed.probeCalls.assert().isEqualTo(0)
            localDelegate.catalog.size.assert().isEqualTo(1)
        }
    }

    @Test
    fun `probe unavailability records issue without inserting and recovers on retryPreparation`(): Unit = runTest {
        listOf(
            StorageUnavailableException("ClickHouse down"),
            SocketTimeoutException("timed out"),
        ).forEach { error ->
            val localDelegate = seededDelegate()
            var failProbe: Exception? = error
            val probed = ProbeStatements(localDelegate) { _, _ ->
                failProbe?.let { throw it }
                freshRows()
            }
            val sink = sinkOf(probed) { 1_000_000L }
            sink.prepare()
            localDelegate.catalog.assert().isEmpty()
            sink.prepared.assert().isFalse()
            sink.preparationIssues().assert().containsKey(ClickHouseCatalogWriter.CATALOG)

            // Once ClickHouse is reachable again, retryPreparation sees fresh rows and settles without inserting.
            failProbe = null
            sink.retryPreparation()
            localDelegate.catalog.assert().isEmpty()
            sink.prepared.assert().isTrue()
            sink.preparationIssues().assert().isEmpty()
        }
    }

    private fun seededDelegate(): RecordingStatements = RecordingStatements().also {
        it.create(schema)
        it.comments["default.${schema.stateFlat}"] =
            "${ClickHouseSinkSchema.FORMAT_COMMENT} ${FlatLineage(listOf(schema.flatFingerprint)).comment}"
    }
}
