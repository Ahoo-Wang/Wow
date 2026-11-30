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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration.Companion.days

/**
 * A dataset's publication as the log holds it, with its scope's flag spelled the way an earlier pre-release wrote it,
 * `artifact.scope.platform`. The format changed in place before 10.0.0 GA, with no upgrade: the earlier key is not
 * read, so such a record serves an artifact that is not tenantless. A pre-release's stores are not carried over.
 */
class DatasetEarlierSpellingSpec {
    private val regions = DatasetDefinition(
        sources = listOf(DatasetSource("r", REGIONS_ID)),
        subject = "r",
        columns = listOf(DatasetColumn("name", from = "r.name")),
    )

    private fun spec(block: AggregateSpec<DatasetState>.() -> Unit) = aggregateSpec(
        datasetModel(
            datasetSources = DatasetSources { SOURCES[it] },
            knownAggregates = KnownAggregates { _, _ -> false },
            datasetWarehouse = MemoryDatasetWarehouse(),
            datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
        ),
        id = ID,
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    /** The artifact the catalog publishes for the regions alone: a shared dimension's, tenantless. */
    private fun published(): DatasetArtifact {
        var artifact: DatasetArtifact? = null
        spec {
            givenCommands(DraftDataset("shop", "regions", regions))
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublished::class)
                expectState { artifact = serving() }
            }
        }
        return checkNotNull(artifact)
    }

    /** The record of [artifact]'s publication, its scope's flag under [key]. */
    private fun record(artifact: DatasetArtifact, key: String): EventRecord {
        val node = WowJson.mapper.valueToTree<ObjectNode>(DatasetPublished(artifact, regions))
        val scope = node.get("artifact").get("scope") as ObjectNode
        scope.remove("tenantless")
        scope.put(key, true)
        return EventRecord.of("analytics-catalog.dataset.DatasetPublished", 1, node.toString())
    }

    @Test
    fun `a publication recorded with the scope's former platform key serves an artifact that is not tenantless`() {
        val artifact = published()
        artifact.scope.tenantless.assert().isTrue()
        artifact.scope.tenant.assert().isNull()
        spec {
            given(DatasetDrafted("shop", "regions", regions, listOf(REGIONS_ID)))
            givenRecords(record(artifact, "tenantless"))
            whenCommand(ReviseDataset(regions)) {
                expectUnchanged()
                expectState { serving()!!.scope.tenantless.assert().isTrue() }
            }
        }
        spec {
            given(DatasetDrafted("shop", "regions", regions, listOf(REGIONS_ID)))
            givenRecords(record(artifact, "platform"))
            whenCommand(ReviseDataset(regions)) {
                expectUnchanged()
                expectState {
                    serving()!!.scope.tenantless.assert().isFalse()
                    serving()!!.scope.tenant.assert().isNull()
                }
            }
        }
    }

    private companion object {
        const val ID = "shop.regions"
    }
}
