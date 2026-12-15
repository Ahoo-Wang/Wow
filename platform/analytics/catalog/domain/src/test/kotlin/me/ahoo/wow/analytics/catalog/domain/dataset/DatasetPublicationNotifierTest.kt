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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContract
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetChannelPromoted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionTargets
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRetired
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRevisionCleared
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRolledBack
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.test.reactorSpec
import me.ahoo.wow.test.stateEvent
import org.junit.jupiter.api.Test

class DatasetPublicationNotifierTest {
    private val datasetType = AnalyticsCatalogContract.Dataset.TYPE

    private fun artifact(version: Int) = (
        DatasetCompiler.compile(DEFINITION, SOURCES, "shop", "orders", version) as DatasetCompilation.Compiled
        ).artifact

    private fun draftState(): DatasetState = DatasetState().apply {
        onSourcing(DatasetDrafted("shop", "orders", DEFINITION, listOf(REGIONS_ID)))
    }

    private fun publishedState(): DatasetState = draftState().apply {
        onSourcing(DatasetPublished(artifact(1), DEFINITION))
        onSourcing(DatasetPublished(artifact(2), DEFINITION))
        onSourcing(
            DatasetDistributionConfigured(
                DatasetDistribution(targets = DatasetDistributionTargets(apps = setOf("eshop")))
            )
        )
        onSourcing(DatasetChannelPromoted(channel = "canary", version = 2))
    }

    @Test
    fun `reactor broadcasts minimal notifications for lifecycle events`() {
        val signals = mutableListOf<DatasetPublicationSignal>()
        val handlers = datasetPublicationNotifierReactorHandlers(DatasetPublicationNotifier { signals.add(it) })
        val ref = datasetType.ref(AnalyticsCatalogContext.TENANT_ID, "shop.orders")
        val active = publishedState()
        val rolledBack = draftState().apply {
            onSourcing(DatasetPublished(artifact(1), DEFINITION))
            onSourcing(DatasetPublished(artifact(2), DEFINITION))
            onSourcing(DatasetRolledBack(version = 1, from = 2))
        }
        val retired = draftState().apply {
            onSourcing(DatasetPublished(artifact(1), DEFINITION))
            onSourcing(DatasetRetired(1))
        }
        val needsRevision = draftState().apply {
            onSourcing(DatasetPublished(artifact(1), DEFINITION))
            onSourcing(DatasetNeedsRevision(listOf("source column removed")))
        }
        val cleared = draftState().apply {
            onSourcing(DatasetPublished(artifact(1), DEFINITION))
            onSourcing(DatasetNeedsRevision(listOf("source column removed")))
            onSourcing(DatasetRevisionCleared(1))
        }
        reactorSpec(handlers) {
            whenEvent(stateEvent(ref, active, DatasetPublished(artifact(2), DEFINITION))) {
                expectNoError()
                signals.map { it.notification.channel to it.notification.catalogVersion }.assert()
                    .containsExactly("stable" to 2, "canary" to 2)
                signals.first().targets.apps.assert().containsExactly("eshop")
                signals.clear()
            }
            whenEvent(stateEvent(ref, rolledBack, DatasetRolledBack(version = 1, from = 2))) {
                expectNoError()
                signals.single().notification.catalogVersion.assert().isEqualTo(1)
                signals.clear()
            }
            whenEvent(stateEvent(ref, retired, DatasetRetired(1))) {
                expectNoError()
                signals.single().notification.status.assert().isEqualTo(DatasetStatus.RETIRED)
                signals.clear()
            }
            whenEvent(stateEvent(ref, needsRevision, DatasetNeedsRevision(listOf("source column removed")))) {
                expectNoError()
                signals.single().notification.status.assert().isEqualTo(DatasetStatus.NEEDS_REVISION)
                signals.clear()
            }
            whenEvent(stateEvent(ref, cleared, DatasetRevisionCleared(1))) {
                expectNoError()
                signals.single().notification.status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                signals.clear()
            }
        }
    }

    @Test
    fun `reactor broadcasts channel promotion and distribution updates while skipping drafts`() {
        val signals = mutableListOf<DatasetPublicationSignal>()
        val handlers = datasetPublicationNotifierReactorHandlers(DatasetPublicationNotifier { signals.add(it) })
        val ref = datasetType.ref(AnalyticsCatalogContext.TENANT_ID, "shop.orders")
        val active = publishedState()
        val draft = draftState()
        val dist = DatasetDistribution(targets = DatasetDistributionTargets(apps = setOf("eshop")))
        reactorSpec(handlers) {
            whenEvent(stateEvent(ref, active, DatasetChannelPromoted(channel = "beta", version = 2))) {
                expectNoError()
                signals.single().notification.channel.assert().isEqualTo("beta")
                signals.single().notification.catalogVersion.assert().isEqualTo(2)
                signals.clear()
            }
            whenEvent(stateEvent(ref, draft, DatasetDistributionConfigured(dist))) {
                expectNoError()
                signals.assert().isEmpty()
            }
            whenEvent(stateEvent(ref, active, DatasetDistributionConfigured(dist))) {
                expectNoError()
                signals.assert().hasSize(2)
            }
        }
        runBlocking { DatasetPublicationNotifier.NONE.notify(signals.first()) }
    }
}
