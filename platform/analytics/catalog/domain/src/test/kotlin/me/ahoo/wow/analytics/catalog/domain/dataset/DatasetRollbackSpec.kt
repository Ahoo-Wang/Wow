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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRequested
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRolledBack
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RollbackDataset
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.MEMBERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days

/**
 * A rollback serves an earlier version only as a publication of its definition would be served today (#7467): it
 * compiles that definition against the sources as they are now. An editor sends it, and an editor may not serve what
 * a publication would refuse or put before an approver.
 */
class DatasetRollbackSpec {
    private val known = KnownAggregates { context, aggregate -> context == "shop" && aggregate == "member" }
    private val catalog = SOURCES.toMutableMap<String, SourceState?>()
    private val warehouse = MemoryDatasetWarehouse()
    private val policy = DatasetPolicy(database = "bi", retention = 7.days)

    private fun spec(
        policy: DatasetPolicy = this.policy,
        block: AggregateSpec<DatasetState>.() -> Unit,
    ) = aggregateSpec(
        datasetModel(
            datasetSources = DatasetSources { catalog[it] },
            knownAggregates = known,
            datasetWarehouse = warehouse,
            datasetPolicy = policy,
        ),
        id = "shop.orders",
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    private fun AggregateSpec<DatasetState>.publishedOnce() {
        whenCommand(DraftDataset("shop", "orders", DEFINITION, title = "Orders")) {
            expectEventTypes(DatasetDrafted::class)
        }
        whenCommand(PublishDataset) { expectEventTypes(DatasetPublished::class) }
    }

    @Test
    fun `a rollback to a version over a source an access policy now governs should be refused`() = spec {
        publishedOnce()
        catalog[MEMBERS_ID] = DatasetFixtures.members(access = "policy")
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetNeedsRevision::class)
            expectState { serving().assert().isNull() }
        }
        warehouse.created.clear()
        whenCommand(RollbackDataset(1)) {
            expectRejected(DatasetRejections.DEFINITION_INVALID) {
                message.assert().contains("the access policy of shop.member decides its rows")
            }
            expectState {
                status.assert().isEqualTo(DatasetStatus.NEEDS_REVISION)
                serving().assert().isNull()
            }
        }
        warehouse.created.assert().isEmpty()
    }

    @Test
    fun `a rollback to a version whose values are more protected now should publish it as they are protected now`() =
        spec {
            publishedOnce()
            catalog[ORDERS_ID] = DatasetFixtures.confidentialOrders()
            whenCommand(RecompileDataset) { expectEventTypes(DatasetPublished::class) }
            whenCommand(RollbackDataset(1)) {
                expectEventTypes(DatasetPublished::class)
                expectState {
                    status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                    current.assert().isEqualTo(3)
                    published()!!.definition.assert().isEqualTo(DEFINITION)
                    serving()!!.fields.first { it.name == "phone" }.sensitivity!!.level.assert()
                        .isEqualTo(SensitivityLevel.CONFIDENTIAL)
                }
            }
            warehouse.created.keys.assert().contains("bi.ds_shop_orders_7458f44cdb_v3")
        }

    @Test
    fun `a rollback whose publication takes an approver should be requested of one`() {
        spec(policy.copy(approvePublications = true)) {
            whenCommand(DraftDataset("shop", "orders", DEFINITION, title = "Orders")) {
                expectEventTypes(DatasetDrafted::class)
            }
            givenCommands(PublishDataset)
            whenCommand(ApproveDatasetPublication, expectedVersion = 2) { expectEventTypes(DatasetPublished::class) }
            val fewer = DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)
            givenCommands(ReviseDataset(fewer, title = "Orders"), PublishDataset)
            whenCommand(ApproveDatasetPublication, expectedVersion = 5) { expectEventTypes(DatasetPublished::class) }
            whenCommand(RollbackDataset(1)) {
                expectEventTypes(DatasetPublicationRequested::class)
                expectState {
                    current.assert().isEqualTo(2)
                    requested.assert().isEqualTo(DEFINITION)
                    requestReasons.single().assert().isEqualTo(DatasetApproval.EveryPublication)
                }
            }
            whenCommand(RollbackDataset(1)) { expectUnchanged() }
            whenCommand(ApproveDatasetPublication, expectedVersion = 7) {
                expectEventTypes(DatasetPublished::class)
                expectState {
                    current.assert().isEqualTo(3)
                    published()!!.definition.assert().isEqualTo(DEFINITION)
                }
            }
        }
    }

    @Test
    fun `a rollback republishing under tighter protection should keep the rolled-back version's title`() = spec {
        givenCommands(
            DraftDataset("shop", "orders", DEFINITION, title = "Version One Title"),
            PublishDataset,
            ReviseDataset(
                DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null),
                title = "Version Two Title",
            ),
            PublishDataset,
            ReviseDataset(
                DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null),
                title = "Unpublished WIP Title",
            ),
        )
        catalog[ORDERS_ID] = DatasetFixtures.confidentialOrders()
        whenCommand(RollbackDataset(1)) {
            expectEventTypes(DatasetPublished::class)
            expectState {
                current.assert().isEqualTo(3)
                serving()!!.title.assert().isEqualTo("Version One Title")
                title.assert().isEqualTo("Unpublished WIP Title")
            }
        }
    }

    @Test
    fun `an approved rollback awaiting an approver should publish under the rolled-back version's title`() {
        val every = listOf(DatasetApproval.EveryPublication)
        val fewer = DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)
        spec(policy.copy(approvePublications = true)) {
            givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders v1"), PublishDataset)
            whenCommand(ApproveDatasetPublication, expectedVersion = 2) { expectEventTypes(DatasetPublished::class) }
            givenCommands(ReviseDataset(fewer, title = "Orders v2"), PublishDataset)
            whenCommand(ApproveDatasetPublication, expectedVersion = 5) { expectEventTypes(DatasetPublished::class) }
            givenCommands(ReviseDataset(DEFINITION, title = "Orders draft"))
            whenCommand(RollbackDataset(1)) {
                expectEvents(DatasetPublicationRequested(DEFINITION, every, title = "Orders v1"))
                expectState {
                    current.assert().isEqualTo(2)
                    requested.assert().isEqualTo(DEFINITION)
                    requestTitle.assert().isEqualTo("Orders v1")
                }
            }
            // Same definition under another title is a distinct request, not a no-op.
            whenCommand(PublishDataset) {
                expectEvents(DatasetPublicationRequested(DEFINITION, every, title = "Orders draft"))
                expectState { requestTitle.assert().isEqualTo("Orders draft") }
            }
            whenCommand(RollbackDataset(1)) {
                expectEvents(DatasetPublicationRequested(DEFINITION, every, title = "Orders v1"))
            }
            whenCommand(RollbackDataset(1)) { expectUnchanged() }
            whenCommand(ApproveDatasetPublication, expectedVersion = 10) {
                expectEventTypes(DatasetPublished::class)
                expectState {
                    current.assert().isEqualTo(3)
                    published()!!.definition.assert().isEqualTo(DEFINITION)
                    serving()!!.title.assert().isEqualTo("Orders v1")
                    title.assert().isEqualTo("Orders draft")
                    requested.assert().isNull()
                    requestTitle.assert().isNull()
                }
            }
        }
    }

    @Test
    fun `an approved rollback to an untitled version keeps a null title instead of the working title`() {
        val every = listOf(DatasetApproval.EveryPublication)
        val fewer = DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)
        spec(policy.copy(approvePublications = true)) {
            givenCommands(DraftDataset("shop", "orders", DEFINITION, title = null), PublishDataset)
            whenCommand(ApproveDatasetPublication, expectedVersion = 2) { expectEventTypes(DatasetPublished::class) }
            givenCommands(ReviseDataset(fewer, title = "Orders draft"), PublishDataset)
            whenCommand(ApproveDatasetPublication, expectedVersion = 5) { expectEventTypes(DatasetPublished::class) }
            whenCommand(RollbackDataset(1)) {
                expectEvents(DatasetPublicationRequested(DEFINITION, every, title = null))
                expectState {
                    title.assert().isEqualTo("Orders draft")
                    requested.assert().isEqualTo(DEFINITION)
                    requestTitle.assert().isNull()
                }
            }
            whenCommand(ApproveDatasetPublication, expectedVersion = 7) {
                expectEventTypes(DatasetPublished::class)
                expectState {
                    current.assert().isEqualTo(3)
                    serving()!!.title.assert().isNull()
                    title.assert().isEqualTo("Orders draft")
                    requested.assert().isNull()
                    requestTitle.assert().isNull()
                }
            }
        }
    }

    @Test
    fun `a rollback to a version that compiles as it was published should serve that version again`() = spec {
        publishedOnce()
        val fewer = DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)
        givenCommands(ReviseDataset(fewer, title = "Orders"), PublishDataset)
        whenCommand(RollbackDataset(1)) {
            expectEvents(DatasetRolledBack(1, from = 2))
            expectState { serving()!!.version.assert().isEqualTo(1) }
        }
    }
}
