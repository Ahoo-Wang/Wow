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

package me.ahoo.wow.analytics.catalog.domain.source

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.source.DraftSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceRevised
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceTableChanged
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS_TABLE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_ID
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_TABLE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.stateRow
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompilation
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompiler
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

/**
 * Sync and dataset binding behavior when a source's table engine, `TableReadMode`, or `tableReadProblem` changes
 * (including `Distributed` tables and rollup sources).
 */
class DistributedSourceSpec {
    private val catalog = FakeCatalog().apply {
        put(ORDERS_TABLE)
        put(STATE_TABLE)
    }
    private val writers = TrustedWriters.of(mapOf(SourceFixtures.SINK to listOf("shop")))
    private val known = KnownAggregates { _, _ -> false }

    private fun spec(id: String, block: AggregateSpec<SourceState>.() -> Unit) = aggregateSpec(
        sourceModel(warehouseCatalog = catalog, trustedWriters = writers, knownAggregates = known),
        id = id,
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    @Test
    fun `sync should detect changes in tableEngine, readMode, and readProblem for analyst sources`() = spec(ORDERS_ID) {
        givenCommands(DraftSource(FakeCatalog.DATABASE, ORDERS))
        catalog.put(ORDERS_TABLE.copy(tableEngine = "Distributed", readMode = TableReadMode.FINAL))
        whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
            expectEventTypes(SourceTableChanged::class)
            expectState {
                tableEngine.assert().isEqualTo("Distributed")
                tableReadMode.assert().isEqualTo(TableReadMode.FINAL)
                tableReadProblem.assert().isNull()
            }
        }
        catalog.put(
            ORDERS_TABLE.copy(
                tableEngine = "Distributed",
                readMode = TableReadMode.UNSUPPORTED,
                readProblem = "has no sharding key",
            ),
        )
        whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
            expectEventTypes(SourceTableChanged::class)
            expectState {
                tableReadMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
                tableReadProblem.assert().isEqualTo("has no sharding key")
            }
        }
        catalog.put(
            ORDERS_TABLE.copy(
                tableEngine = "Distributed",
                readMode = TableReadMode.UNSUPPORTED,
                readProblem = "has an unsupported sharding key (rand())",
            ),
        )
        whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
            expectEventTypes(SourceTableChanged::class)
            expectState { tableReadProblem.assert().isEqualTo("has an unsupported sharding key (rand())") }
        }
        whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) { expectUnchanged() }
    }

    @Test
    fun `sync should detect changes in tableEngine, readMode, and readProblem for Wow sources`() = spec(STATE_ID) {
        catalog.rows += stateRow()
        givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }

        catalog.put(STATE_TABLE.copy(tableEngine = "Distributed", readMode = TableReadMode.FINAL))
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
            expectEventTypes(WowEnrichmentAdopted::class)
            expectState {
                tableEngine.assert().isEqualTo("Distributed")
                tableReadMode.assert().isEqualTo(TableReadMode.FINAL)
            }
        }
        catalog.put(
            STATE_TABLE.copy(
                tableEngine = "Distributed",
                readMode = TableReadMode.UNSUPPORTED,
                readProblem = "has no sharding key",
            ),
        )
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
            expectEventTypes(WowEnrichmentAdopted::class)
            expectState {
                tableReadMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
                tableReadProblem.assert().isEqualTo("has no sharding key")
            }
        }
        catalog.put(
            STATE_TABLE.copy(
                tableEngine = "Distributed",
                readMode = TableReadMode.UNSUPPORTED,
                readProblem = "has an unsupported sharding key (rand())",
            ),
        )
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
            expectEventTypes(WowEnrichmentAdopted::class)
            expectState { tableReadProblem.assert().isEqualTo("has an unsupported sharding key (rand())") }
        }
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
    }

    @Test
    fun `an unverified Distributed source and an unsupported rollup source should be refused as non-absent`() {
        fun distributed(table: String, mode: TableReadMode?, problem: String? = null) = SourceState().apply {
            onSourcing(
                SourceDrafted(
                    "warehouse",
                    "clickhouse",
                    "analytics",
                    table,
                    "uuid-$table",
                    "Distributed",
                    listOf(SourceColumn("tenant_id", "String"), SourceColumn("quantity", "Int64")),
                    mode,
                    problem,
                ),
            )
            onSourcing(SourceRevised(tenantColumn = "tenant_id"))
            onSourcing(SourceSensitivityReviewed(listOf(FieldSensitivity("tenant_id"))))
            onSourcing(SourceReviewed)
        }

        val unverifiedDef = DatasetDefinition(
            sources = listOf(DatasetSource("s", "dist")),
            subject = "s",
            columns = listOf(DatasetColumn("quantity", from = "s.quantity")),
        )
        val unverified = DatasetCompiler.compile(
            unverifiedDef,
            mapOf("dist" to distributed("shop__unknown__state", null)),
            "shop",
            "unknown_dist",
            1,
        ) as DatasetCompilation.Invalid
        unverified.absent.assert().isFalse()
        unverified.problems.single().assert().contains("shop__unknown__state", "Distributed")

        val rollupDef = DatasetDefinition(
            sources = listOf(DatasetSource("s", "ok")),
            subject = "s",
            rollups = listOf(
                DatasetRollup(
                    alias = "r",
                    sourceId = "bad",
                    groupBy = listOf(DatasetRollupKey("tenant", "r.tenant_id")),
                    metrics = listOf(DatasetRollupMetric("total", DatasetRollupFunction.SUM, "r.quantity")),
                ),
            ),
            joins = listOf(DatasetJoin("r", on = listOf(DatasetJoinKey("s.tenant_id", "r.tenant")))),
            columns = listOf(DatasetColumn("total", from = "r.total")),
        )
        val rollupInvalid = DatasetCompiler.compile(
            rollupDef,
            mapOf(
                "ok" to distributed("shop__order__state", TableReadMode.FINAL),
                "bad" to distributed("shop__bad__state", TableReadMode.UNSUPPORTED, "has no sharding key"),
            ),
            "shop",
            "orders_rollup_bad",
            1,
        ) as DatasetCompilation.Invalid
        rollupInvalid.absent.assert().isFalse()
        rollupInvalid.problems.first().assert().contains("shop__bad__state", "has no sharding key")
    }

    @Test
    fun `Merge, Buffer, and Alias sources without a recorded readMode should fail closed as UNSUPPORTED with their own reason`() {
        listOf("Merge", "Buffer", "Alias").forEach { engine ->
            val source = SourceState().apply {
                onSourcing(
                    SourceDrafted(
                        "warehouse",
                        "clickhouse",
                        "analytics",
                        "shop__${engine.lowercase()}__state",
                        "uuid-$engine",
                        engine,
                        listOf(SourceColumn("tenant_id", "String"), SourceColumn("quantity", "Int64")),
                        tableReadMode = null,
                        tableReadProblem = null,
                    ),
                )
                onSourcing(SourceRevised(tenantColumn = "tenant_id"))
                onSourcing(SourceSensitivityReviewed(listOf(FieldSensitivity("tenant_id"))))
                onSourcing(SourceReviewed)
            }
            source.effectiveReadMode().assert().describedAs(engine).isEqualTo(TableReadMode.UNSUPPORTED)
            val compiled = DatasetCompiler.compile(
                DatasetDefinition(
                    sources = listOf(DatasetSource("s", "fwd")),
                    subject = "s",
                    columns = listOf(DatasetColumn("quantity", from = "s.quantity")),
                ),
                mapOf("fwd" to source),
                "shop",
                "fwd_ds",
                1,
            ) as DatasetCompilation.Invalid
            compiled.absent.assert().isFalse()
            compiled.problems.single().assert()
                .contains("shop__${engine.lowercase()}__state", "[$engine]", "read the table behind it instead")
                .doesNotContain("Distributed")
        }
    }
}
