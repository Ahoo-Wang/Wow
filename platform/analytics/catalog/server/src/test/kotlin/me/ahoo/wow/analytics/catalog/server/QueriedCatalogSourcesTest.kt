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

package me.ahoo.wow.analytics.catalog.server

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContract
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourceKind
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentRefused
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.DatabaseWatchSnapshot
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.SnapshotQueries
import me.ahoo.wow.query.read.QueryNotServedException
import me.ahoo.wow.query.schema.QueryModelRef
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.security.MessageDigest
import java.time.Duration

/** The sources the catalog holds, read from their snapshots as a job reading the whole model. */
class QueriedCatalogSourcesTest {
    @Test
    fun `the tables of the sources held in a database, not missing, should be read`(): Unit = runBlocking {
        val asked = mutableListOf<ListQuery>()
        fun held(table: String): Snapshot<SourceState> = mockk {
            every { state } returns mockk { every { this@mockk.table } returns table }
        }
        val rows = mockk<SnapshotQueries<SourceState>> {
            every { list(any()) } answers {
                asked += firstArg<ListQuery>()
                flowOf(held("orders"), held("customers"))
            }
        }
        val api = mockk<NodeQueryApi> {
            every { trusted().unbounded().snapshots(SourceState::class.java) } returns rows
        }
        QueriedCatalogSources { api }.present("ch", "db").assert().containsExactlyInAnyOrder("orders", "customers")
        (asked.single().filter as AndFilter).operands.assert()
            .contains(
                EqualFilter.of(QueryField("state.connection"), "ch"),
                EqualFilter.of(QueryField("state.database"), "db"),
                EqualFilter.of(QueryField("state.missing"), false),
            )
    }

    @Test
    fun `a node that serves no snapshot query should propagate QueryNotServedException into catalog watch health`() {
        val source = AnalyticsCatalogContract.Source.TYPE
        val api = mockk<NodeQueryApi> {
            every { trusted().unbounded().snapshots(SourceState::class.java) } throws
                QueryNotServedException(QueryModelRef.Snapshot(source))
        }
        val sources = QueriedCatalogSources { api }
        assertThrows<QueryNotServedException> { runBlocking { sources.present("ch", "db") } }
        assertThrows<QueryNotServedException> { runBlocking { sources.held("ch", "db") } }

        val warehouse = object : WarehouseCatalog by WarehouseCatalog.NONE {
            override val connection: String = "ch"
            override val databases: List<String> = listOf("db")
            override suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot> =
                mapOf("db" to DatabaseWatchSnapshot(emptyList(), emptyMap()))
        }
        val watcher = CatalogWatcher(warehouse, { mockk() }, Duration.ofSeconds(1), sources, testCatalogServerLaunch)
        assertThrows<QueryNotServedException> { runBlocking { watcher.look() } }
        watcher.healthSnapshot().failingDatabases.assert()
            .isEqualTo(mapOf("db" to QueryNotServedException::class.java.name))
    }

    /** An analyst's source of a table no dataset can read. */
    private val analyst = SourceState().apply {
        onSourcing(
            SourceDrafted(
                connection = "ch",
                engine = "clickhouse",
                database = "db",
                table = "orders",
                tableUuid = "u-orders",
                tableEngine = "Merge",
                columns = listOf(SourceColumn("id", "String"), SourceColumn("n", "UInt32")),
                tableReadMode = TableReadMode.UNSUPPORTED,
                tableReadProblem = "is a Merge table",
            ),
        )
    }

    private val adoptedRow = WowEnrichment(
        service = "shop-service",
        context = "shop",
        aggregate = "order",
        role = "state",
        ownership = "tenant",
        fingerprint = "fp-1",
        writer = "sink",
        writtenAt = "2026-10-20 10:00:00.000",
        access = "default",
    )

    /** A Wow source another row disputes. */
    private val wow = SourceState().apply {
        onSourcing(
            WowEnrichmentAdopted(
                connection = "ch",
                engine = "clickhouse",
                database = "db",
                table = "shop__order__state",
                tableUuid = "u-state",
                tableEngine = "ReplacingMergeTree",
                columns = emptyList(),
                enrichment = adoptedRow,
                tenantColumn = "tenant_id",
                tableReadMode = TableReadMode.FINAL,
            ),
        )
        onSourcing(WowEnrichmentRefused(listOf("another row"), listOf("a policy")))
    }

    @Test
    fun `what is held of a source should be in the words a watch pass lists its table in`(): Unit = runBlocking {
        fun snapshot(held: SourceState): Snapshot<SourceState> = mockk { every { state } returns held }
        val rows = mockk<SnapshotQueries<SourceState>> {
            every { list(any()) } answers { flowOf(snapshot(analyst), snapshot(wow)) }
        }
        val api = mockk<NodeQueryApi> {
            every { trusted().unbounded().snapshots(SourceState::class.java) } returns rows
        }
        val held = QueriedCatalogSources { api }.held("ch", "db")
        held.keys.assert().isEqualTo(QueriedCatalogSources { api }.present("ch", "db"))
        held["orders"].assert().isEqualTo(
            HeldCatalogSource(
                table = "orders",
                tableUuid = "u-orders",
                tableEngine = "Merge",
                readState = "UNSUPPORTED:is a Merge table",
                columnsHash = MessageDigest.getInstance("SHA-256").digest("id String\nn UInt32".toByteArray())
                    .joinToString("") { "%02x".format(it) },
                kind = SourceKind.ANALYST,
            ),
        )
        // Without columns there is no digest to compare, not the digest of nothing.
        held["shop__order__state"].assert().isEqualTo(
            HeldCatalogSource(
                table = "shop__order__state",
                tableUuid = "u-state",
                tableEngine = "ReplacingMergeTree",
                readState = "FINAL",
                columnsHash = "",
                kind = SourceKind.WOW,
                enrichment = adoptedRow,
                refusals = listOf("another row"),
                governedBy = listOf("a policy"),
            ),
        )
    }

    @Test
    fun `columns containing a newline leave columnsHash empty while spaces keep their digest`(): Unit = runBlocking {
        fun snapshot(held: SourceState): Snapshot<SourceState> = mockk { every { state } returns held }
        val newlineState = SourceState().apply {
            onSourcing(
                SourceDrafted(
                    connection = "ch",
                    engine = "clickhouse",
                    database = "db",
                    table = "weird_newline",
                    tableUuid = "u-weird",
                    tableEngine = "MergeTree",
                    columns = listOf(SourceColumn("a String\nb", "Int8")),
                    tableReadMode = TableReadMode.DIRECT,
                ),
            )
        }
        val spaceState = SourceState().apply {
            onSourcing(
                SourceDrafted(
                    connection = "ch",
                    engine = "clickhouse",
                    database = "db",
                    table = "spaced_col",
                    tableUuid = "u-space",
                    tableEngine = "MergeTree",
                    columns = listOf(SourceColumn("net amount", "Int8")),
                    tableReadMode = TableReadMode.DIRECT,
                ),
            )
        }
        val weirdRows = mockk<SnapshotQueries<SourceState>> {
            every { list(any()) } returns flowOf(snapshot(newlineState), snapshot(spaceState))
        }
        val weirdApi = mockk<NodeQueryApi> {
            every { trusted().unbounded().snapshots(SourceState::class.java) } returns weirdRows
        }
        val weirdHeld = QueriedCatalogSources { weirdApi }.held("ch", "db")
        weirdHeld.getValue("weird_newline")!!.columnsHash.assert().isEmpty()
        weirdHeld.getValue("spaced_col")!!.columnsHash.assert().isNotEmpty()
    }
}
