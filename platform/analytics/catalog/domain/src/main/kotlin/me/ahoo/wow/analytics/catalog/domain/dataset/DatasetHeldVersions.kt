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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.decide.reject

/** [definition] as the next version, against the catalog's [sources] and the [policy]'s database. */
internal suspend fun DatasetState.compiled(
    definition: DatasetDefinition,
    sources: DatasetSources,
    policy: DatasetPolicy,
    title: String? = this.title,
): DatasetCompilation = DatasetCompiler.compile(
    definition,
    statesOf(definition, sources),
    context,
    name,
    nextVersion(),
    policy.database,
    title,
    approvedOnly = policy.approveSources,
)

/**
 * Rejects serving [version], another one than the current, when it would give a value or a row that a publication
 * of its definition would not give today ([DatasetExposure]): a channel or an override serves a version as a
 * rollback to it would.
 */
internal suspend fun DatasetState.requireHeld(
    version: Int,
    sources: DatasetSources,
    warehouse: DatasetWarehouse,
    policy: DatasetPolicy,
) {
    if (version == current) return
    val pinned = checkNotNull(version(version))
    val compiled = compiled(pinned.definition, sources, policy, pinned.artifact.title)
    val problems = DatasetExposure.of(pinned.artifact, compiled, warehouse.describe(pinned.artifact.select))
    if (problems.isNotEmpty()) {
        reject(
            DatasetRejections.DEFINITION_INVALID,
            "Version $version of $context.$name would not be published as it is today: ${problems.joinToString(" ")}",
        )
    }
}

/**
 * The distribution once no channel and no override gives a version that a publication of its definition would
 * protect more today, or whose view gives a number or a time in another type than its source holds it in
 * ([DatasetExposure]): each such pin gives [serving] instead, the version the dataset serves from now on. Null when
 * that changes nothing, and while the dataset serves none: its pins are held once it serves one. Otherwise a version
 * whose definition does not compile for now (its source under review, its table gone) stays, as the current one goes on
 * serving then ([DatasetExposure.exposed]).
 */
internal suspend fun DatasetState.pinsHeld(
    serving: Int?,
    sources: DatasetSources,
    warehouse: DatasetWarehouse,
    policy: DatasetPolicy,
): DatasetDistributionConfigured? {
    if (serving == null) return null
    val exposed = (pinnedVersions(distribution) - serving).mapNotNull { version(it) }.filter { pinned ->
        val compiled = compiled(pinned.definition, sources, policy, pinned.artifact.title)
        DatasetExposure.exposed(pinned.artifact, compiled, warehouse.describe(pinned.artifact.select))
    }.mapTo(HashSet()) { it.artifact.version }
    if (exposed.isEmpty()) return null
    fun held(pins: Map<String, Int>) = pins.mapValues { if (it.value in exposed) serving else it.value }
    return DatasetDistributionConfigured(
        distribution.copy(channels = held(distribution.channels), appOverrides = held(distribution.appOverrides)),
    )
}

/** The catalog's sources that [definition] reads, by their ids, each null when there is none. */
internal suspend fun statesOf(definition: DatasetDefinition, sources: DatasetSources): Map<String, SourceState?> =
    sourcesOf(definition).associateWith { sources.source(it) }

internal fun sourcesOf(definition: DatasetDefinition): List<String> =
    (definition.sources.map { it.sourceId } + definition.rollups.map { it.sourceId }).distinct()
