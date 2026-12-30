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
import me.ahoo.wow.analytics.catalog.api.dataset.ConfigureDatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetChannelPromoted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionTargets
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRetired
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetViewsDropped
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PromoteDatasetChannel
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RetireDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RollbackDataset
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.source.SourceRejections
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days

class DatasetDistributionSpec {
    private val known = KnownAggregates { _, _ -> false }
    private val catalog = SOURCES.toMutableMap<String, SourceState?>()
    private val sources = DatasetSources { catalog[it] }
    private val warehouse = MemoryDatasetWarehouse()
    private val policy = DatasetPolicy(database = "bi", retention = 7.days)

    private fun spec(id: String = ID, block: AggregateSpec<DatasetState>.() -> Unit) = aggregateSpec(
        datasetModel(
            datasetSources = sources,
            knownAggregates = known,
            datasetWarehouse = warehouse,
            datasetPolicy = policy,
        ),
        id = id,
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    @Test
    fun `draft distribution should pre-configure targets without DDL and reject promoting unpublished versions`() = spec {
        whenCommand(DraftDataset("shop", "orders", DEFINITION, title = "Orders")) {
            expectEventTypes(DatasetDrafted::class)
        }
        val draftDist = DatasetDistribution(
            targets = DatasetDistributionTargets(
                apps = setOf("eshop-web"),
                contexts = setOf("ordering"),
                tags = setOf("retail"),
                catalogHosted = true,
            ),
        )
        warehouse.failing = "distribution must never call warehouse DDL"
        whenCommand(ConfigureDatasetDistribution(draftDist)) {
            expectEvents(DatasetDistributionConfigured(draftDist))
        }
        whenCommand(ConfigureDatasetDistribution(draftDist)) { expectUnchanged() }
        whenCommand(PromoteDatasetChannel("stable", 1)) {
            expectRejected(DatasetRejections.NOT_PUBLISHED)
        }
    }

    @Test
    fun `configuring distribution and promoting channels should never trigger warehouse DDL recompilation`() = spec {
        givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"), PublishDataset)
        val v2Def = DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)
        givenCommands(ReviseDataset(v2Def, title = "Orders v2"), PublishDataset)
        val createdCount = warehouse.created.size
        createdCount.assert().isEqualTo(2)

        // Break the warehouse to prove zero DDL recompilation occurs on distribution commands.
        warehouse.failing = "warehouse must not be invoked by distribution changes"
        val configured = DatasetDistribution(
            targets = DatasetDistributionTargets(
                apps = setOf("eshop-web", "pilot-app"),
                contexts = setOf("ordering"),
                tags = setOf("retail", "sales"),
                catalogHosted = true,
            ),
            channels = mapOf("stable" to 1, "canary" to 2),
            appOverrides = mapOf("pilot-app" to 2),
        )
        whenCommand(ConfigureDatasetDistribution(configured)) {
            expectEvents(DatasetDistributionConfigured(configured))
            expectState {
                distribution.assert().isEqualTo(configured)
                current.assert().isEqualTo(2)
                resolvedVersion("stable", app = "eshop-web")!!.artifact.version.assert().isEqualTo(1)
                resolvedVersion("canary", app = "eshop-web")!!.artifact.version.assert().isEqualTo(2)
                resolvedVersion("stable", app = "pilot-app")!!.artifact.version.assert().isEqualTo(2)
                resolvedVersion("beta", app = "eshop-web")!!.artifact.version.assert().isEqualTo(1)
                serving()!!.version.assert().isEqualTo(1)
            }
        }
        whenCommand(PromoteDatasetChannel("stable", 2)) {
            expectEvents(DatasetChannelPromoted("stable", 2, previousVersion = 1))
            expectState { serving()!!.version.assert().isEqualTo(2) }
        }
        whenCommand(PromoteDatasetChannel("stable", 2)) { expectUnchanged() }
        whenCommand(PromoteDatasetChannel("stable", 1)) {
            expectEvents(DatasetChannelPromoted("stable", 1, previousVersion = 2))
            expectState { serving()!!.version.assert().isEqualTo(1) }
        }
        warehouse.created.size.assert().isEqualTo(createdCount)
    }

    @Test
    fun `distribution commands should validate compiled versions, channel names, target entries and retired status`() =
        spec {
            givenCommands(DraftDataset("shop", "orders", DEFINITION), PublishDataset)
            // Non-existent version in channels or appOverrides is rejected.
            whenCommand(
                ConfigureDatasetDistribution(DatasetDistribution(channels = mapOf("stable" to 99))),
            ) {
                expectRejected(SourceRejections.INVALID) { message.assert().contains("Version 99") }
            }
            whenCommand(
                ConfigureDatasetDistribution(DatasetDistribution(appOverrides = mapOf("eshop" to 0))),
            ) {
                expectRejected(SourceRejections.INVALID) { message.assert().contains("Version 0") }
            }
            // Malformed channel name or blank target identifiers are rejected.
            whenCommand(
                ConfigureDatasetDistribution(DatasetDistribution(channels = mapOf("bad channel" to 1))),
            ) {
                expectRejected(SourceRejections.INVALID)
            }
            whenCommand(
                ConfigureDatasetDistribution(
                    DatasetDistribution(targets = DatasetDistributionTargets(apps = setOf("  "))),
                ),
            ) {
                expectRejected(SourceRejections.INVALID)
            }
            whenCommand(
                ConfigureDatasetDistribution(DatasetDistribution(appOverrides = mapOf("" to 1))),
            ) {
                expectRejected(SourceRejections.INVALID)
            }
            // PromoteDatasetChannel validates channel name and version existence.
            whenCommand(PromoteDatasetChannel("1bad", 1)) {
                expectRejected(SourceRejections.INVALID)
            }
            whenCommand(PromoteDatasetChannel("canary", 2)) {
                expectRejected(SourceRejections.INVALID) { message.assert().contains("Version 2") }
            }
            // Promoting a channel on a retired dataset is rejected.
            whenCommand(RetireDataset) { expectEventTypes(DatasetRetired::class) }
            whenCommand(PromoteDatasetChannel("stable", 1)) {
                expectRejected(DatasetRejections.NOT_PUBLISHED)
            }
        }

    @Test
    fun `target matching should use OR semantics and channel resolution should honor appOverrides precedence`() {
        val targets = DatasetDistributionTargets(
            apps = setOf("orders-svc"),
            contexts = setOf("ordering"),
            tags = setOf("retail"),
            catalogHosted = false,
        )
        // Unfiltered matches everything.
        targets.matches().assert().isTrue()
        // OR matching across apps, contexts, tags.
        targets.matches(app = "orders-svc").assert().isTrue()
        targets.matches(contexts = setOf("ordering", "billing")).assert().isTrue()
        targets.matches(tags = setOf("retail")).assert().isTrue()
        targets.matches(app = "other-svc", tags = setOf("retail")).assert().isTrue()
        targets.matches(app = "other-svc", contexts = setOf("billing"), tags = setOf("finance")).assert().isFalse()

        // Explicit canary-only channel does not leak to stable unless appOverrides pins it.
        val canaryOnly = DatasetDistribution(
            channels = mapOf("canary" to 2),
            appOverrides = mapOf("vip-app" to 2),
        )
        canaryOnly.resolveVersion("canary", fallbackCurrent = 2).assert().isEqualTo(2)
        canaryOnly.resolveVersion("stable", fallbackCurrent = 2).assert().isNull()
        canaryOnly.resolveVersion("stable", app = "vip-app", fallbackCurrent = 2).assert().isEqualTo(2)
    }

    @Test
    fun `first canary promotion when channels are empty should preserve stable on current`() = spec {
        givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"), PublishDataset)
        val v2Def = DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)
        givenCommands(ReviseDataset(v2Def, title = "Orders v2"), PublishDataset)

        whenCommand(PromoteDatasetChannel("canary", 2)) {
            expectState {
                distribution.channels[DatasetDistribution.CANARY_CHANNEL].assert().isEqualTo(2)
                distribution.channels[DatasetDistribution.STABLE_CHANNEL].assert().isEqualTo(2)
                resolvedVersion(DatasetDistribution.STABLE_CHANNEL)!!.artifact.version.assert().isEqualTo(2)
                serving()!!.version.assert().isEqualTo(2)
            }
        }
    }

    private fun AggregateSpec<DatasetState>.twoVersions() {
        givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"), PublishDataset)
        givenCommands(ReviseDataset(FEWER, title = "Orders v2"), PublishDataset)
    }

    @Test
    fun `the first pin of another channel should pin stable to the current version, whichever it pins`() = spec {
        twoVersions()
        // No pin yet: every channel is given the current version.
        whenCommand(PromoteDatasetChannel("canary", 1)) {
            expectEvents(
                DatasetChannelPromoted("stable", 2, previousVersion = null),
                DatasetChannelPromoted("canary", 1, previousVersion = null),
            )
            expectState {
                distribution.channels.assert().isEqualTo(mapOf("stable" to 2, "canary" to 1))
                serving()!!.version.assert().isEqualTo(2)
                resolvedVersion("canary")!!.artifact.version.assert().isEqualTo(1)
                // A channel without a pin is given stable's, as it was given the current one.
                resolvedVersion("beta")!!.artifact.version.assert().isEqualTo(2)
            }
        }
        whenCommand(PromoteDatasetChannel("canary", 1)) { expectUnchanged() }
        // Stable is pinned now: a later pin moves its own channel alone.
        whenCommand(PromoteDatasetChannel("canary", 2)) {
            expectEvents(DatasetChannelPromoted("canary", 2, previousVersion = 1))
        }
        whenCommand(PromoteDatasetChannel("beta", 1)) {
            expectEvents(DatasetChannelPromoted("beta", 1, previousVersion = null))
            expectState { serving()!!.version.assert().isEqualTo(2) }
        }
    }

    @Test
    fun `the first pin of another channel should pin stable to the version a rollback serves`() = spec {
        twoVersions()
        givenCommands(RollbackDataset(1))
        whenCommand(PromoteDatasetChannel("canary", 2)) {
            expectEvents(
                DatasetChannelPromoted("stable", 1, previousVersion = null),
                DatasetChannelPromoted("canary", 2, previousVersion = null),
            )
            expectState { serving()!!.version.assert().isEqualTo(1) }
        }
    }

    @Test
    fun `a first pin of stable should be the only one`() = spec {
        twoVersions()
        whenCommand(PromoteDatasetChannel("stable", 1)) {
            expectEvents(DatasetChannelPromoted("stable", 1, previousVersion = null))
            expectState { distribution.channels.assert().isEqualTo(mapOf("stable" to 1)) }
        }
    }

    @Test
    fun `a distribution that names other channels alone should give stable nothing, and a promotion after it too`() =
        spec {
            twoVersions()
            val canaryOnly = DatasetDistribution(channels = mapOf("canary" to 2))
            whenCommand(ConfigureDatasetDistribution(canaryOnly)) {
                expectEvents(DatasetDistributionConfigured(canaryOnly))
                expectState { resolvedVersion("stable").assert().isNull() }
            }
            whenCommand(PromoteDatasetChannel("canary", 1)) {
                expectEvents(DatasetChannelPromoted("canary", 1, previousVersion = 2))
                expectState { serving().assert().isNull() }
            }
        }

    @Test
    fun `a pin of an application alone is no channel's, so the first channel still pins stable`() = spec {
        twoVersions()
        givenCommands(ConfigureDatasetDistribution(DatasetDistribution(appOverrides = mapOf("web" to 1))))
        whenCommand(PromoteDatasetChannel("canary", 1)) {
            expectEvents(
                DatasetChannelPromoted("stable", 2, previousVersion = null),
                DatasetChannelPromoted("canary", 1, previousVersion = null),
            )
            expectState { distribution.appOverrides.assert().isEqualTo(mapOf("web" to 1)) }
        }
    }

    @Test
    fun `stable should be pinned to a current version whose view is made again when it was dropped`() = spec {
        twoVersions()
        // What a drop took while the current version was published, as the event of the drop says.
        val current = warehouse.created.keys.last()
        given(DatasetViewsDropped(listOf(current)))
        warehouse.created.remove(current)
        whenCommand(PromoteDatasetChannel("canary", 1)) {
            expectEvents(
                DatasetChannelPromoted("stable", 2, previousVersion = null),
                DatasetChannelPromoted("canary", 1, previousVersion = null),
            )
            expectState { droppedVersions.assert().isEmpty() }
        }
        warehouse.created.keys.assert().contains(current)
    }

    private companion object {
        val ID = AnalyticsCatalogContext.datasetIdOf("shop", "orders")
        val FEWER = DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)
    }
}
