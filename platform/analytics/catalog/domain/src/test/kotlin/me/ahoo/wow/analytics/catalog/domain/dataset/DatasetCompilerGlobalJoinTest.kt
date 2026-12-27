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

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.MEMBERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import org.junit.jupiter.api.Test

/** Verifies every compiled table join emits `GLOBAL` while `ARRAY JOIN` clauses stay plain. */
class DatasetCompilerGlobalJoinTest {
    @Test
    fun `every right-hand shape emits GLOBAL for both INNER and LEFT, never before ARRAY JOIN`() {
        val allSources = SOURCES + ("credits" to creditsSource())
        listOf(
            DatasetJoinKind.INNER to "GLOBAL INNER JOIN ",
            DatasetJoinKind.LEFT to "GLOBAL LEFT JOIN ",
        ).forEach { (kind, expectedKeyword) ->
            val compiled = DatasetCompiler.compile(
                definitionFor(kind),
                allSources,
                "shop",
                "all_joins_${kind.name.lowercase()}",
                1,
            ) as DatasetCompilation.Compiled
            val select = compiled.artifact.select
            val joinLines = select.lines().filter { it.contains("JOIN ") && !it.startsWith("LEFT ARRAY JOIN") }
            joinLines.assert().describedAs(kind.name).hasSize(4)
            joinLines.forEach { line ->
                line.startsWith(expectedKeyword).assert().describedAs("${kind.name}: $line").isTrue()
            }
            select.assert().describedAs(kind.name)
                .doesNotContain("GLOBAL ARRAY JOIN")
                .doesNotContain("GLOBAL LEFT ARRAY JOIN")
        }
    }

    private fun definitionFor(kind: DatasetJoinKind): DatasetDefinition = DatasetDefinition(
        sources = listOf(
            DatasetSource("o", ORDERS_ID),
            DatasetSource("r", REGIONS_ID),
            DatasetSource("m", MEMBERS_ID),
            DatasetSource("cr", "credits"),
        ),
        subject = "o",
        unnests = listOf(
            DatasetUnnest("line", "cr.state.lines"),
            DatasetUnnest("tag", "line.tags"),
        ),
        rollups = listOf(
            DatasetRollup(
                alias = "w",
                sourceId = ORDERS_ID,
                groupBy = listOf(
                    DatasetRollupKey("tenant", "w.tenant"),
                    DatasetRollupKey("member", "w.member_id"),
                ),
                metrics = listOf(DatasetRollupMetric("total", DatasetRollupFunction.SUM, "w.amount")),
            ),
        ),
        joins = listOf(
            DatasetJoin("r", listOf(DatasetJoinKey("o.region", "r.code")), kind),
            DatasetJoin(
                "m",
                listOf(DatasetJoinKey("o.tenant", "m.tenant_id"), DatasetJoinKey("o.member_id", "m.id")),
                kind,
            ),
            DatasetJoin(
                "cr",
                listOf(
                    DatasetJoinKey("o.tenant", "cr.tenant_id"),
                    DatasetJoinKey("o.member_id", "line.orderId"),
                ),
                kind,
            ),
            DatasetJoin(
                "w",
                listOf(DatasetJoinKey("o.tenant", "w.tenant"), DatasetJoinKey("o.member_id", "w.member")),
                kind,
                // The orders belong to owners: their totals are joined by an exemption alone.
                accessMode = JoinAccessMode.REFERENCE_ONLY,
            ),
        ),
        columns = listOf(
            DatasetColumn("region", from = "r.name"),
            DatasetColumn("member", from = "m.id"),
            DatasetColumn("code", from = "tag.code"),
            DatasetColumn("total", from = "w.total"),
        ),
    )

    private fun creditsSource(): SourceState = DatasetFixtures.members().apply {
        val cols = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("id", "String"),
            SourceColumn("state", "String"),
        ) + DatasetFixtures.ACCESS_COLUMNS
        onSourcing(
            WowEnrichmentAdopted(
                connection = "warehouse",
                engine = "clickhouse",
                database = "analytics",
                table = "shop__credit__state",
                tableUuid = "u-credit",
                tableEngine = "ReplacingMergeTree",
                columns = cols,
                enrichment = WowEnrichment(
                    service = "shop-service",
                    context = "shop",
                    aggregate = "credit",
                    role = "state",
                    ownership = "tenant",
                    fingerprint = "fp",
                    writer = "w",
                    writtenAt = "t",
                    access = "default",
                ),
                tenantColumn = "tenant_id",
                declaredPaths = listOf(
                    "state.lines",
                    "state.lines.orderId",
                    "state.lines.tags",
                    "state.lines.tags.code",
                ),
                describedColumns = cols,
                pathTypes = listOf(
                    SourcePathType("state.lines", SourcePathType.ARRAY, arrayDepth = 0),
                    SourcePathType("state.lines.orderId", SourcePathType.SCALAR, "string", arrayDepth = 1),
                    SourcePathType("state.lines.tags", SourcePathType.ARRAY, arrayDepth = 1),
                    SourcePathType("state.lines.tags.code", SourcePathType.SCALAR, "string", arrayDepth = 2),
                ),
                tableReadMode = TableReadMode.FINAL,
            ),
        )
    }
}
