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
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.MEMBERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/**
 * A warehouse outage leaves a sound dataset serving, unless the published version protects less than today (#10663).
 */
class DatasetWarehouseOutageSpec {
    private val known = KnownAggregates { context, aggregate -> context == "shop" && aggregate == "member" }
    private val catalog = SOURCES.toMutableMap<String, SourceState?>()
    private val warehouse = MemoryDatasetWarehouse()

    private fun spec(block: AggregateSpec<DatasetState>.() -> Unit) = aggregateSpec(
        datasetModel(
            datasetSources = DatasetSources { catalog[it] },
            knownAggregates = known,
            datasetWarehouse = warehouse,
            datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
        ),
        id = AnalyticsCatalogContext.datasetIdOf("shop", "orders"),
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    private fun AggregateSpec<DatasetState>.drafted() {
        whenCommand(
            DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
        ) { expectEventTypes(DatasetDrafted::class) }
    }

    private fun tighterMembers(): SourceState = DatasetFixtures.MEMBERS.let { members ->
        SourceState().apply {
            onSourcing(
                WowEnrichmentAdopted(
                    connection = members.connection,
                    engine = members.engine,
                    database = members.database,
                    table = members.table,
                    tableUuid = members.tableUuid,
                    tableEngine = members.tableEngine,
                    columns = members.columns,
                    enrichment = members.enrichment!!,
                    tenantColumn = "tenant_id",
                    ownerColumn = "owner_id",
                    spaceColumn = "space_id",
                    sensitivity = listOf(
                        SourceFixtures.PHONE.copy(level = SensitivityLevel.CONFIDENTIAL),
                        SourceFixtures.CARD,
                        FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL),
                    ),
                    declaredPaths = members.declaredPaths,
                    describedColumns = members.columns,
                    tableReadMode = TableReadMode.FINAL,
                ),
            )
        }
    }

    @Test
    fun `a warehouse that does not answer should leave the dataset as it was, and fail its publication`() = spec {
        drafted()
        givenCommands(PublishDataset)
        // Whether the view still holds is the warehouse's to say, and it says nothing.
        warehouse.outage = IllegalStateException("Unexpected result status 429")
        catalog[REGIONS_ID] = null
        whenCommand(RecompileDataset) {
            expectError<IllegalStateException>()
            expectState {
                status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                problems.assert().isEmpty()
                serving()!!.version.assert().isEqualTo(1)
            }
        }
        catalog[REGIONS_ID] = SOURCES[REGIONS_ID]
        givenCommands(ReviseDataset(DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)))
        // A failed command, which is retried, not a refused view.
        whenCommand(PublishDataset) {
            expectError<IllegalStateException>()
            expectState { serving()!!.version.assert().isEqualTo(1) }
        }
        warehouse.outage = null
        whenCommand(PublishDataset) {
            expectEventTypes(DatasetPublished::class)
            expectState { serving()!!.version.assert().isEqualTo(2) }
        }
    }

    @Test
    fun `a version less protected than today should be served no more though the warehouse does not answer`() = spec {
        drafted()
        givenCommands(PublishDataset)
        catalog[MEMBERS_ID] = tighterMembers()
        warehouse.outage = IllegalStateException("Unexpected result status 429")
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetNeedsRevision::class)
            expectScheduled(RECOMPILE, RecompileDataset, ScheduleRule.after(5.minutes))
            expectState {
                stillServing.assert().isFalse()
                serving().assert().isNull()
                problems.assert().isNotEmpty()
            }
        }
        // It ended the serving: the failure is the command's now, which its retries and its parking show.
        whenCommand(RecompileDataset) { expectError<IllegalStateException>() }
        warehouse.outage = null
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetPublished::class)
            expectState { serving()!!.version.assert().isEqualTo(2) }
        }
    }

    private companion object {
        const val RECOMPILE = "analytics-catalog.dataset.RecompileDataset"
    }
}
