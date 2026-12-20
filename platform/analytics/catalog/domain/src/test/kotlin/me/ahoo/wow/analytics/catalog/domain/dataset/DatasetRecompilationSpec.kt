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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContract
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetChannelPromoted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRetired
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRevised
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.source.SourceTableMissing
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.test.query.memoryQueries
import me.ahoo.wow.test.sagaSpec
import me.ahoo.wow.test.stateEvent
import org.junit.jupiter.api.Test

class DatasetRecompilationSpec {
    private val source = AnalyticsCatalogContract.Source.TYPE
    private val dataset = AnalyticsCatalogContract.Dataset.TYPE

    private fun state(name: String, block: DatasetState.() -> Unit = {}) = DatasetState().apply {
        onSourcing(DatasetDrafted("shop", name, DEFINITION, listOf(REGIONS_ID)))
        block()
    }

    /** The second version, which no longer reads the regions. */
    private fun withoutRegions(): DatasetPublished {
        val definition = DEFINITION.copy(
            sources = DEFINITION.sources.filter { it.sourceId != REGIONS_ID },
            joins = DEFINITION.joins.filter { it.alias != "r" },
            columns = DEFINITION.columns.filter { it.name != "region" },
        )
        val compiled = DatasetCompiler.compile(definition, SOURCES, "shop", "orders", 2)
        return DatasetPublished((compiled as DatasetCompilation.Compiled).artifact, definition)
    }

    private fun published(name: String, block: DatasetState.() -> Unit = {}) = state(name) {
        val artifact = (
            DatasetCompiler.compile(
                DEFINITION,
                SOURCES,
                "shop",
                name,
                1
            ) as DatasetCompilation.Compiled
            ).artifact
        onSourcing(DatasetPublished(artifact, DEFINITION))
        block()
    }

    @Test
    fun `a source's change should recompile each published dataset whose published definition reads it`() {
        val datasets = listOf(
            published("orders"),
            published("broken") { onSourcing(DatasetNeedsRevision(listOf("gone"))) },
            state("draft"),
            published("retired") { onSourcing(DatasetRetired(1)) },
            // Revised to read no region since, but still published as it was: recompiled.
            published(
                "revised"
            ) { onSourcing(DatasetRevised(DEFINITION.copy(sources = DEFINITION.sources.take(2)), listOf())) },
            // Published since without the regions, which the version its channel gives still reads: recompiled.
            published("pinned") {
                onSourcing(withoutRegions())
                onSourcing(DatasetChannelPromoted("stable", 1))
            },
            // The same, with no pin to that version: nothing of it reads the regions.
            published("moved") { onSourcing(withoutRegions()) },
        )
        // The saga lists the datasets as trusted code, through the real query engine.
        val queries = memoryQueries {
            snapshots(
                dataset,
                *datasets.map { "shop.${it.name}" to it }.toTypedArray(),
                tenantId = AnalyticsCatalogContext.TENANT_ID,
            )
        }
        sagaSpec(datasetRecompilationHandlers()) {
            givenQueries(queries)
            whenEvent(
                stateEvent(
                    source.ref(AnalyticsCatalogContext.TENANT_ID, REGIONS_ID),
                    DatasetFixtures.REGIONS,
                    SourceTableMissing
                )
            ) {
                expectCommands(RecompileDataset, RecompileDataset, RecompileDataset, RecompileDataset)
                // One command per dataset; the saga lists them unsorted, so their order is not what it does.
                commands.map { it.ref.id }.assert()
                    .containsExactlyInAnyOrder("shop.orders", "shop.broken", "shop.revised", "shop.pinned")
            }
            whenEvent(
                stateEvent(
                    source.ref(AnalyticsCatalogContext.TENANT_ID, "other"),
                    DatasetFixtures.REGIONS,
                    SourceTableMissing
                )
            ) {
                expectNoCommand()
            }
        }
    }
}
