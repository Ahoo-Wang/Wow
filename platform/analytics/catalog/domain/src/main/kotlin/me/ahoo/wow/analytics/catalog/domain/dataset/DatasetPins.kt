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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetVersion
import me.ahoo.wow.analytics.catalog.domain.source.SourceRejections
import me.ahoo.wow.api.decide.reject

/**
 * Validates distribution channels and application overrides on [state], guards new pins against weakened protection
 * ([requireHeld]), and moves existing pins that no longer hold ([held]).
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
     * Rejects serving [version] when its warehouse view was dropped after retirement or when, for another version than
     * the current one, it would give a value or a row that a publication of its definition would not give today
     * ([DatasetExposure]): a channel or an override serves a version as a rollback to it would.
     */
    suspend fun requireHeld(version: Int, compilations: DatasetCompilations) {
        if (version in state.droppedVersions) {
            reject(
                DatasetRejections.DEFINITION_INVALID,
                "Version $version of ${state.context}.${state.name} has no warehouse view: its view was dropped " +
                    "after retirement. Roll back to version $version (RollbackDataset) first to recreate its view.",
            )
        }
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
     * The distribution once no channel and no override gives a dropped version or a version that its sources protect
     * more today, or hold in other types ([DatasetExposure]): each such pin gives [serving] instead, the version the
     * dataset serves from now on. Null when that changes nothing, and while the dataset serves none: its pins are held
     * once it serves one. A version whose definition does not compile for now (its source under review, its table gone)
     * stays, as the current one goes on serving then ([DatasetExposure.exposed]).
     */
    suspend fun held(
        serving: DatasetVersion?,
        compilations: DatasetCompilations,
    ): DatasetDistributionConfigured? {
        val served = serving?.artifact?.version ?: return null
        val distribution = state.distribution
        val dropped = state.droppedVersions.toSet()
        val moved = (pinnedVersions(distribution) - served).mapNotNull { state.version(it) }.filter { pinned ->
            pinned.artifact.version in dropped ||
                DatasetExposure.exposed(
                    pinned.artifact,
                    compilations.of(pinned.definition, pinned.artifact.title).today,
                )
        }.mapTo(HashSet()) { it.artifact.version }
        if (moved.isEmpty()) return null
        fun held(pins: Map<String, Int>) = pins.mapValues { if (it.value in moved) served else it.value }
        return DatasetDistributionConfigured(
            distribution.copy(channels = held(distribution.channels), appOverrides = held(distribution.appOverrides)),
        )
    }
}
