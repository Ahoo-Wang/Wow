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
import me.ahoo.wow.analytics.catalog.api.dataset.ApproveDatasetPublication
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRequested
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReadUse
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitiveValue
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RollbackDataset
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

/** An approver approves the reasons a publication was requested for, and no other (#9855). */
class DatasetApprovalSpec {
    private val catalog = SOURCES.toMutableMap<String, SourceState?>()
    private val northern = DEFINITION.copy(filters = listOf("r.name = 'North'"))

    private fun spec(block: AggregateSpec<DatasetState>.() -> Unit) = aggregateSpec(
        datasetModel(
            datasetSources = DatasetSources { catalog[it] },
            knownAggregates = KnownAggregates { _, _ -> false },
            datasetWarehouse = MemoryDatasetWarehouse(),
            datasetPolicy = DatasetPolicy(database = "bi", approvePublications = true),
        ),
        id = "shop.orders",
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    private fun regionNames(level: SensitivityLevel?) {
        catalog[REGIONS_ID] = DatasetFixtures.analyst(
            "regions",
            REGIONS.columns,
            sensitivity = listOf(FieldSensitivity("code"), FieldSensitivity("name", level)),
            tenantless = true,
        )
    }

    private fun AggregateSpec<DatasetState>.refusedFor(reason: String, version: Int) =
        whenCommand(ApproveDatasetPublication, expectedVersion = version) {
            expectRejected(DatasetRejections.NOT_REQUESTED) { message.assert().contains(reason) }
            expectState { requested.assert().isNotNull() }
        }

    @Test
    fun `an approval should be refused for a reason the request did not give, until it is requested with it`() = spec {
        givenCommands(DraftDataset("shop", "orders", northern), PublishDataset)
        var version = 2
        for (level in listOf(SensitivityLevel.DISPLAY, SensitivityLevel.CONFIDENTIAL)) {
            regionNames(level)
            val approval = DatasetApproval.SensitiveRead(
                use = DatasetReadUse.FILTER,
                name = "1",
                values = listOf(DatasetSensitiveValue("r.name", level)),
            )
            val reason = "The filter 1 reads the sensitive values [r.name ($level)]"
            refusedFor("$reason. Publish it again", version)
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublicationRequested::class)
                expectState { requestReasons.assert().contains(approval) }
            }
            version++
            whenCommand(PublishDataset) { expectUnchanged() }
        }
        whenCommand(ApproveDatasetPublication, expectedVersion = version) { expectEventTypes(DatasetPublished::class) }
    }

    @Test
    fun `an approval should be given when a reason the request gave is gone`() = spec {
        regionNames(SensitivityLevel.DISPLAY)
        givenCommands(DraftDataset("shop", "orders", northern), PublishDataset)
        regionNames(null)
        whenCommand(ApproveDatasetPublication, expectedVersion = 2) { expectEventTypes(DatasetPublished::class) }
    }

    @Test
    fun `a switch back awaiting an approver should be requested again with its new reason`() = spec {
        givenCommands(DraftDataset("shop", "orders", northern), PublishDataset)
        whenCommand(ApproveDatasetPublication, expectedVersion = 2) { expectEventTypes(DatasetPublished::class) }
        givenCommands(ReviseDataset(DEFINITION), PublishDataset)
        whenCommand(ApproveDatasetPublication, expectedVersion = 5) { expectEventTypes(DatasetPublished::class) }
        givenCommands(RollbackDataset(1))
        regionNames(SensitivityLevel.DISPLAY)
        refusedFor("Switch the dataset back to it again", version = 7)
        whenCommand(RollbackDataset(1)) {
            expectEventTypes(DatasetPublicationRequested::class)
            expectState { requested.assert().isEqualTo(northern) }
        }
        whenCommand(ApproveDatasetPublication, expectedVersion = 8) { expectEventTypes(DatasetPublished::class) }
    }
}
