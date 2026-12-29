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

package me.ahoo.wow.analytics.catalog.domain

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.ApproveDatasetPublication
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RefuseDatasetPublication
import me.ahoo.wow.analytics.catalog.api.source.ApproveSensitivityChange
import me.ahoo.wow.analytics.catalog.api.source.ApproveSource
import me.ahoo.wow.analytics.catalog.api.source.DraftSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.MarkSourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.ReviewSourceSensitivity
import me.ahoo.wow.analytics.catalog.api.source.ReviseSource
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.CARD
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS_TABLE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.PHONE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_ID
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_TABLE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.stateRow
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetPolicy
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetSources
import me.ahoo.wow.analytics.catalog.domain.dataset.MemoryDatasetWarehouse
import me.ahoo.wow.analytics.catalog.domain.dataset.datasetModel
import me.ahoo.wow.analytics.catalog.domain.source.SourceRejections
import me.ahoo.wow.analytics.catalog.domain.source.sourceModel
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

/**
 * Rule (#10492): every approver decision names the version of the record it was decided over (`expectedVersion`),
 * and `ApproveSensitivityChange` names at least one pending key.
 */
class ApprovalPreconditionsSpec {
    private val catalog = FakeCatalog().apply {
        put(ORDERS_TABLE)
        put(STATE_TABLE)
    }
    private val writers = TrustedWriters.of(mapOf(SourceFixtures.SINK to listOf("shop")))
    private val known = KnownAggregates { context, aggregate -> context == "crm" && aggregate == "member" }

    @Test
    fun `MarkSourceReviewed and ApproveSource should refuse a command without expectedVersion`() {
        aggregateSpec(
            sourceModel(warehouseCatalog = catalog, trustedWriters = writers, knownAggregates = known),
            id = ORDERS_ID,
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            val all = ORDERS_TABLE.columns.filter {
                it.type.contains("String")
            }.map { FieldSensitivity(it.name) }
            givenCommands(
                DraftSource(FakeCatalog.DATABASE, ORDERS),
                ReviseSource("tenant"),
                ReviewSourceSensitivity(all),
            )
            whenCommand(MarkSourceReviewed) {
                expectRejected(CatalogApprovals.VERSION_REQUIRED) { message.assert().contains("If-Match") }
            }
            whenCommand(ApproveSource) {
                expectRejected(CatalogApprovals.VERSION_REQUIRED) { message.assert().contains("If-Match") }
            }
        }
    }

    @Test
    fun `ApproveSensitivityChange should refuse a command without expectedVersion or with an empty key list`() {
        catalog.rows += stateRow()
        aggregateSpec(
            sourceModel(warehouseCatalog = catalog, trustedWriters = writers, knownAggregates = known),
            id = STATE_ID,
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))
            catalog.rows += stateRow(
                sensitive = listOf(PHONE),
                fingerprint = "lower",
                writtenAt = "2026-10-19 12:00:00.000",
            )
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))
            whenCommand(ApproveSensitivityChange(listOf(CARD.path))) {
                expectRejected(CatalogApprovals.VERSION_REQUIRED) { message.assert().contains("If-Match") }
            }
            whenCommand(ApproveSensitivityChange(emptyList()), expectedVersion = 2) {
                expectRejected(SourceRejections.INVALID)
            }
        }
    }

    @Test
    fun `ApproveDatasetPublication and RefuseDatasetPublication should refuse a command without expectedVersion`() {
        val sources = DatasetSources { DatasetFixtures.SOURCES[it] }
        aggregateSpec(
            datasetModel(
                datasetSources = sources,
                knownAggregates = known,
                datasetWarehouse = MemoryDatasetWarehouse(),
                datasetPolicy = DatasetPolicy(approvePublications = true),
            ),
            id = AnalyticsCatalogContext.datasetIdOf("shop", "orders"),
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(
                DraftDataset("shop", "orders", DatasetFixtures.DEFINITION),
                PublishDataset,
            )
            whenCommand(ApproveDatasetPublication) {
                expectRejected(CatalogApprovals.VERSION_REQUIRED) { message.assert().contains("If-Match") }
            }
            whenCommand(RefuseDatasetPublication("not yet")) {
                expectRejected(CatalogApprovals.VERSION_REQUIRED) { message.assert().contains("If-Match") }
            }
        }
    }
}
