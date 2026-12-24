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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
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

    private val withoutRegions = DEFINITION.copy(
        sources = DEFINITION.sources.filter { it.sourceId != REGIONS_ID },
        joins = DEFINITION.joins.filter { it.alias != "r" },
        columns = DEFINITION.columns.filter { it.name != "region" },
    )

    private fun publication(definition: DatasetDefinition, version: Int = 1): DatasetPublished {
        val compiled = DatasetCompiler.compile(definition, SOURCES, "shop", "orders", version)
        return DatasetPublished((compiled as DatasetCompilation.Compiled).artifact, definition)
    }

    private fun published(
        name: String,
        first: DatasetDefinition = DEFINITION,
        block: DatasetState.() -> Unit = {},
    ) = state(name) {
        onSourcing(publication(first))
        block()
    }

    @Test
    fun `a source's change should recompile each dataset one of whose definitions reads it, published or not`() {
        val datasets = listOf(
            published("orders"),
            published("broken") { onSourcing(DatasetNeedsRevision(listOf("gone"))) },
            // A publication of these may be under way, with the source read before it changed: no snapshot shows it.
            state("draft"),
            published("retired") { onSourcing(DatasetRetired(1)) },
            published("extended", withoutRegions) { onSourcing(DatasetRevised(DEFINITION, listOf(REGIONS_ID))) },
            // Revised to read no region since, but still published as it was.
            published("revised") { onSourcing(DatasetRevised(withoutRegions, listOf())) },
            // Published and revised since without the regions, which the first version still reads: a channel gives it, or
            // a rollback or a promotion to it may be under way.
            published("moved") {
                onSourcing(DatasetRevised(withoutRegions, listOf()))
                onSourcing(publication(withoutRegions, 2))
            },
            published("other", withoutRegions) { onSourcing(DatasetRevised(withoutRegions, listOf())) },
        )
        // The saga lists the datasets as trusted code, through the real query engine.
        val queries = memoryQueries {
            snapshots(
                dataset,
                *datasets.map { "shop.${it.name}" to it }.toTypedArray(),
                tenantId = AnalyticsCatalogContext.TENANT_ID,
            )
            snapshots(
                source,
                REGIONS_ID to DatasetFixtures.REGIONS,
                "other" to DatasetFixtures.REGIONS,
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
                // One command per dataset; the saga lists them unsorted, so their order is not what it does.
                expectCommands(*Array(datasets.size - 1) { RecompileDataset })
                commands.map { it.ref.id }.assert()
                    .containsExactlyInAnyOrder(*(datasets.map { "shop.${it.name}" } - "shop.other").toTypedArray())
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

    @Test
    fun `a source's change should be tried again until the datasets read the source as it left it`() {
        val tenant = AnalyticsCatalogContext.TENANT_ID
        val regions = DatasetFixtures.REGIONS
        val queries = memoryQueries {
            snapshots(dataset, "shop.orders" to published("orders"), tenantId = tenant)
            snapshot(source, REGIONS_ID, regions, tenant, version = 1)
        }
        val changed = stateEvent(source.ref(tenant, REGIONS_ID), regions, SourceTableMissing, version = 2)
        sagaSpec(datasetRecompilationHandlers()) {
            givenQueries(queries)
            whenEvent(changed) { expectRetried() }
            queries.snapshot(source, REGIONS_ID, regions, tenant, version = 2)
            whenEvent(changed) { expectCommands(RecompileDataset) }
        }
    }

    @Test
    fun `a dataset publication should wait for its snapshot and then recompile against current sources`() {
        val tenant = AnalyticsCatalogContext.TENANT_ID
        val ref = dataset.ref(tenant, "shop.orders")
        val publishedState = published("orders")
        val event = publication(DEFINITION)
        val queries = memoryQueries { }
        val publishedEvent = stateEvent(ref, publishedState, event, version = 2)
        sagaSpec(datasetRecompilationHandlers()) {
            givenQueries(queries)
            whenEvent(publishedEvent) { expectRetried() }
            queries.snapshot(dataset, "shop.orders", state("orders"), tenant, version = 1)
            whenEvent(publishedEvent) { expectRetried() }
            queries.snapshot(dataset, "shop.orders", publishedState, tenant, version = 2)
            whenEvent(publishedEvent) {
                expectCommands(RecompileDataset)
                commands.single().ref.assert().isEqualTo(ref)
            }
        }
    }

    @Test
    fun `a recompiled dataset publication should not trigger another recompilation`() {
        val tenant = AnalyticsCatalogContext.TENANT_ID
        val ref = dataset.ref(tenant, "shop.orders")
        val publishedState = published("orders")
        val recompiled = publication(DEFINITION, version = 2).copy(recompiled = true)
        val queries = memoryQueries { }
        sagaSpec(datasetRecompilationHandlers()) {
            givenQueries(queries)
            whenEvent(stateEvent(ref, publishedState, recompiled, version = 3)) {
                expectNoCommand()
            }
        }
    }
}
