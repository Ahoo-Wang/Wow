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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetVersion
import me.ahoo.wow.analytics.catalog.domain.source.SourceRejections
import me.ahoo.wow.api.decide.reject

/**
 * Validates distribution channels and application overrides on [state], guards new pins against weakened protection
 * ([requireHeld]), creates the dropped view of a version pinned again ([requireView]), and holds the existing pins to
 * their sources and their views ([held]).
 */
internal class DatasetPins(private val state: DatasetState) {
    fun requireValid(distribution: DatasetDistribution) {
        val targets = distribution.targets
        if (targets.apps.any { it.isBlank() } ||
            targets.contexts.any { it.isBlank() } ||
            targets.tags.any { it.isBlank() }
        ) {
            reject(
                SourceRejections.INVALID,
                "Distribution targets (apps, contexts, tags) must not contain blank values.",
            )
        }
        distribution.channels.forEach { (channel, version) ->
            if (!Dataset.NAME.matches(channel)) {
                reject(
                    SourceRejections.INVALID,
                    "$channel is not a channel name: a letter, then letters, digits, _ and -.",
                )
            }
            requireCompiled(version)
        }
        distribution.appOverrides.forEach { (app, version) ->
            if (app.isBlank()) {
                reject(SourceRejections.INVALID, "Distribution appOverrides must not contain a blank app name.")
            }
            requireCompiled(version)
        }
    }

    fun requireCompiled(version: Int) {
        if (state.version(version) == null) {
            reject(
                SourceRejections.INVALID,
                "Version $version of ${state.context}.${state.name} was never published.",
            )
        }
    }

    /**
     * Rejects serving [version], for another version than the current one, when it would give a value or a row that a
     * publication of its definition would not give today ([DatasetExposure]): a channel or an override serves a version
     * as a rollback to it would.
     */
    suspend fun requireHeld(version: Int, compilations: DatasetCompilations) {
        if (version == state.current) return
        val pinned = checkNotNull(state.version(version))
        val compiled = compilations.of(pinned.definition, pinned.artifact.title).publishable
        val problems = DatasetExposure.unpinnable(pinned.artifact, compiled)
        if (problems.isNotEmpty()) {
            reject(
                DatasetRejections.DEFINITION_INVALID,
                "Version $version of ${state.context}.${state.name} would not be published as it is today: " +
                    problems.joinToString(" "),
            )
        }
    }

    /**
     * Creates [version]'s view again where it is gone, as a rollback to it does: the end of a retirement dropped it, as
     * the state knows, or as only the warehouse does when that drop's own commit was lost. A retired dataset serves no
     * version: the publication or the rollback that ends its retirement creates the views of its pins ([held]). A
     * version no query node could read is refused, whether or not its view is there, and the view stays.
     */
    suspend fun requireView(version: Int, warehouse: DatasetWarehouse) {
        if (state.status == DatasetStatus.RETIRED) return
        val artifact = checkNotNull(state.version(version)).artifact
        DatasetKeys.requireReadable(artifact, warehouse)
        if (version !in state.droppedVersions && warehouse.columnsOf(artifact) != null) return
        DatasetKeys.createCommandView(artifact, warehouse)
    }

    /**
     * The distribution once every channel and every override gives a version that may be served and has a view. A pin
     * to a version that its sources protect more today, or hold in other types ([DatasetExposure]), gives [serving]
     * instead, the version the dataset serves from now on. One to a version whose view was dropped keeps it:
     * [warehouse] creates the view again, and the pin moves only when that is refused. What ends a retirement creates
     * the view of every version it keeps pinned, known as dropped or not: the drop at the end of a retirement takes
     * them before its event is stored, which it never is when its append fails or its node stops. A recompilation
     * gives no [warehouse]: what it ends for protection never waits for DDL, and a pin without a view moves. A version
     * whose definition does not compile for now (its source under review, its table gone) stays, as the current one
     * goes on serving then ([DatasetExposure.exposed]).
     *
     * Null when no pin moved and no view known as dropped was created, and while the dataset serves no version: its
     * pins are held once it serves one. The event tells the state that the views of the versions it pins are there: a
     * view known as dropped gives it even when the distribution is the same.
     */
    suspend fun held(
        serving: DatasetVersion?,
        compilations: DatasetCompilations,
        warehouse: DatasetWarehouse? = null,
    ): DatasetDistributionConfigured? {
        val served = serving?.artifact?.version ?: return null
        val distribution = state.distribution
        val (exposed, holding) = (pinnedVersions(distribution) - served).mapNotNull { state.version(it) }
            .partition { pinned ->
                DatasetExposure.exposed(
                    pinned.artifact,
                    compilations.of(pinned.definition, pinned.artifact.title).today,
                )
            }
        val (dropped, unknown) = holding.partition { it.artifact.version in state.droppedVersions }
        val doubted = if (state.status == DatasetStatus.RETIRED) dropped + unknown else dropped
        val lost = doubted.filterNot { createdAgain(it.artifact, warehouse) }
        val moved = (exposed + lost).mapTo(HashSet()) { it.artifact.version }
        if (moved.isEmpty() && dropped.isEmpty()) return null
        fun held(pins: Map<String, Int>) = pins.mapValues { if (it.value in moved) served else it.value }
        return DatasetDistributionConfigured(
            distribution.copy(channels = held(distribution.channels), appOverrides = held(distribution.appOverrides)),
        )
    }

    private suspend fun createdAgain(artifact: DatasetArtifact, warehouse: DatasetWarehouse?): Boolean {
        if (warehouse == null) return false
        return try {
            DatasetKeys.createRecompiledView(artifact, warehouse)
            true
        } catch (refused: DatasetWarehouseException) {
            logger.warn {
                "Moving the pins of ${state.context}.${state.name} off version ${artifact.version}: the view " +
                    "${artifact.database}.${artifact.view} cannot be created again: ${refused.message}"
            }
            false
        }
    }

    private companion object {
        val logger = KotlinLogging.logger {}
    }
}
