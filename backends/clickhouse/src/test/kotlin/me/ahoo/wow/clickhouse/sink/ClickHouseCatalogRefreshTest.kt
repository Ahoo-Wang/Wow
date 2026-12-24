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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

class ClickHouseCatalogRefreshTest {
    private val statements = RecordingStatements()

    private fun sinks(options: ClickHouseSinkOptions = ClickHouseSinkOptions()) =
        ClickHouseSinks(statements, CatalogFixtures.MANIFEST, options)

    @Test
    fun `a running sink should refresh its wow_catalog rows once catalogRefreshEvery elapses`(): Unit = runTest {
        val schema = sinks().schemaOf(CatalogFixtures.MEMBER)
        var now = 0L
        val sink = ClickHouseSink(
            schema,
            statements,
            Ddl.VALIDATE,
            catalog = { sinks().catalogOf(CatalogFixtures.MEMBER) },
            recheckEvery = 10.milliseconds,
            catalogRefreshEvery = 100.milliseconds,
            clock = { now },
        )
        statements.create(schema)
        statements.comments["default.crm__member__state_flat"] =
            "${ClickHouseSinkSchema.FORMAT_COMMENT} ${FlatLineage(listOf(schema.flatFingerprint)).comment}"

        now = 1_000L
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 1)))
        statements.catalog.size.assert().isEqualTo(1)

        // Recheck due (50ms >= 10ms), refresh not yet due (50ms < 100ms): no redundant catalog write.
        now = 1_050L
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 2)))
        statements.catalog.size.assert().isEqualTo(1)

        // Refresh due (120ms >= 100ms): re-appends with a distinct deduplication token so written_at advances.
        now = 1_120L
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 3)))
        statements.catalog.size.assert().isEqualTo(2)
        statements.catalog[0].third.assert().isNotEqualTo(statements.catalog[1].third)

        // With ddl = NONE, prepare() also refreshes once catalogRefreshEvery elapses.
        val noneStatements = RecordingStatements().apply {
            tables["default.crm__member__state"] = ClickHouseSinkSchema.STATE_COLUMNS
        }
        var noneNow = 1_000L
        val noneSink = ClickHouseSink(
            schema,
            noneStatements,
            Ddl.NONE,
            catalog = { sinks().catalogOf(CatalogFixtures.MEMBER) },
            catalogRefreshEvery = 100.milliseconds,
            clock = { noneNow },
        )
        noneSink.prepare()
        noneStatements.catalog.size.assert().isEqualTo(1)
        noneNow = 1_050L
        noneSink.prepare()
        noneStatements.catalog.size.assert().isEqualTo(1)
        noneNow = 1_150L
        noneSink.prepare()
        noneStatements.catalog.size.assert().isEqualTo(2)

        assertThrows<IllegalArgumentException> {
            ClickHouseSink(schema, noneStatements, Ddl.NONE, catalogRefreshEvery = 0.milliseconds)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `idle sinks refresh wow_catalog on a periodic timer and stop on close`(): Unit = runTest {
        var now = 0L
        val refreshEvery = 15.minutes
        val sinks = ClickHouseSinks(
            statements,
            CatalogFixtures.MANIFEST,
            ClickHouseSinkOptions(ddl = Ddl.NONE),
            clock = { now },
            catalogRefreshEvery = refreshEvery,
        )
        statements.tables["default.crm__member__state"] = ClickHouseSinkSchema.STATE_COLUMNS
        val sink = sinks.sinkOf("crm", "member")
        sink.prepare()
        statements.catalog.size.assert().isEqualTo(1)

        sinks.startCatalogRefresh(interval = refreshEvery, scope = backgroundScope)
        // Before refresh interval elapses, no extra insert happens.
        now = 10.minutes.inWholeMilliseconds
        advanceTimeBy(10.minutes.inWholeMilliseconds)
        runCurrent()
        statements.catalog.size.assert().isEqualTo(1)

        // Once 15m elapses, the idle sink refreshes wow_catalog without any writes.
        now = 15.minutes.inWholeMilliseconds
        advanceTimeBy(5.minutes.inWholeMilliseconds)
        runCurrent()
        statements.catalog.size.assert().isEqualTo(2)

        // Closing ClickHouseSinks cancels the periodic refresh timer cleanly.
        sinks.close()
        now = 30.minutes.inWholeMilliseconds
        advanceTimeBy(15.minutes.inWholeMilliseconds)
        runCurrent()
        statements.catalog.size.assert().isEqualTo(2)
    }

    @Test
    fun `ddl auto refreshes wow_catalog before recheckEvery, and refreshOpenedSinks handles errors, cancellation, and default scope`(): Unit =
        runTest {
            var now = 0L
            val autoSchema = sinks().schemaOf(CatalogFixtures.MEMBER)
            statements.create(autoSchema)
            statements.comments["default.crm__member__state_flat"] =
                "${ClickHouseSinkSchema.FORMAT_COMMENT} ${FlatLineage(listOf(autoSchema.flatFingerprint)).comment}"
            val autoSink = ClickHouseSink(
                autoSchema,
                statements,
                Ddl.AUTO,
                catalog = { sinks().catalogOf(CatalogFixtures.MEMBER) },
                recheckEvery = 30.minutes,
                clock = { now },
                catalogRefreshEvery = 15.minutes,
            )
            autoSink.prepare()
            statements.catalog.size.assert().isEqualTo(1)
            now = 15.minutes.inWholeMilliseconds
            autoSink.prepare()
            statements.catalog.size.assert().isEqualTo(2)

            assertThrows<IllegalArgumentException> { sinks().startCatalogRefresh(0.milliseconds) }
            val failingStatements = object : ClickHouseStatements by statements {
                override suspend fun execute(sql: String) {
                    throw IllegalStateException("transient ddl failure")
                }
            }
            val managed = ClickHouseSinks(
                failingStatements,
                CatalogFixtures.MANIFEST,
                ClickHouseSinkOptions(ddl = Ddl.AUTO),
            )
            managed.sinkOf("crm", "member")
            managed.refreshOpenedSinks()

            val cancellingStatements = object : ClickHouseStatements by statements {
                override suspend fun execute(sql: String) {
                    throw CancellationException("stopped")
                }
            }
            val cancelling = ClickHouseSinks(
                cancellingStatements,
                CatalogFixtures.MANIFEST,
                ClickHouseSinkOptions(ddl = Ddl.AUTO),
            )
            cancelling.sinkOf("crm", "member")
            assertThrows<CancellationException> { cancelling.refreshOpenedSinks() }

            val owned = sinks(ClickHouseSinkOptions(ddl = Ddl.NONE))
            owned.startCatalogRefresh(15.minutes)
            owned.startCatalogRefresh(15.minutes)
            owned.close()
        }

    @Test
    fun `failed periodic wow_catalog refresh backs off on prepare and recovers via retryPreparation or next interval`(): Unit =
        runTest {
            var now = 0L
            val autoSchema = sinks().schemaOf(CatalogFixtures.MEMBER)
            statements.create(autoSchema)
            statements.comments["default.crm__member__state_flat"] =
                "${ClickHouseSinkSchema.FORMAT_COMMENT} ${FlatLineage(listOf(autoSchema.flatFingerprint)).comment}"
            val sink = ClickHouseSink(
                autoSchema,
                statements,
                Ddl.AUTO,
                catalog = { sinks().catalogOf(CatalogFixtures.MEMBER) },
                recheckEvery = 30.minutes,
                clock = { now },
                catalogRefreshEvery = 15.minutes,
            )
            sink.prepare()
            statements.catalog.size.assert().isEqualTo(1)

            // Refresh fails at +15m -> backs off on prepare() for another 15m and marks sink unprepared.
            now += 15.minutes.inWholeMilliseconds
            statements.failCatalog = IllegalStateException("temporarily unwritable")
            sink.prepare()
            sink.prepared.assert().isFalse()
            statements.failCatalog = null
            sink.prepare()
            statements.catalog.size.assert().isEqualTo(1)

            // retryPreparation() recovers the failed periodic refresh immediately without waiting another 15m.
            sink.retryPreparation()
            sink.prepared.assert().isTrue()
            statements.catalog.size.assert().isEqualTo(2)

            // If retryPreparation() is not called, UNKNOWN_TABLE during periodic refresh clears issues and backs off.
            now += 15.minutes.inWholeMilliseconds
            statements.failCatalog =
                ServerException(ClickHouseFailures.UNKNOWN_TABLE_CODE, "Table does not exist", 404, "q-1")
            sink.prepare()
            sink.prepared.assert().isTrue()
            statements.failCatalog = null
            sink.prepare()
            statements.catalog.size.assert().isEqualTo(2)

            // After another 15m passes, refresh retries and succeeds.
            now += 15.minutes.inWholeMilliseconds
            sink.prepare()
            statements.catalog.size.assert().isEqualTo(3)
        }
}
