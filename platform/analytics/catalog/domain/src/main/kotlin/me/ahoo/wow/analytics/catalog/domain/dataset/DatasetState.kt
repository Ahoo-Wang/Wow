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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetChannelPromoted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRefused
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRequested
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRetired
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRevised
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRevisionCleared
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRolledBack
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetVersion
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetViewsDropped

/**
 * A dataset of the catalog: its name, its working definition and the sources it reads, and its published [versions],
 * of which queries read the [current] one ([published]).
 */
class DatasetState {
    var context: String = ""
        private set
    var name: String = ""
        private set
    var title: String? = null
        private set
    var definition: DatasetDefinition? = null
        private set

    /** The ids of the catalog's sources the definition reads. */
    var sources: List<String> = emptyList()
        private set
    var status: DatasetStatus = DatasetStatus.DRAFT
        private set

    /** Every published version, oldest first. */
    var versions: List<DatasetVersion> = emptyList()
        private set

    /** The version queries read: 0 before the first publication. */
    var current: Int = 0
        private set

    /** The definition whose publication awaits an approver, and why it does; null when none does. */
    var requested: DatasetDefinition? = null
        private set
    var requestReasons: List<String> = emptyList()
        private set

    /** Why the published definition needs revision, while the dataset [DatasetStatus.NEEDS_REVISION]. */
    var problems: List<String> = emptyList()
        private set

    /** Whether a dataset that needs revision still serves its published version ([DatasetNeedsRevision.serving]). */
    var stillServing: Boolean = false
        private set

    /** Whether a retired dataset's views were dropped. */
    var dropped: Boolean = false
        private set

    /** How the dataset is distributed across subscribing applications and channels. */
    var distribution: DatasetDistribution = DatasetDistribution.DEFAULT
        private set

    /** The version queries read, or null before the first publication. */
    fun published(): DatasetVersion? = version(current)

    /** Resolves the compiled [DatasetVersion] for [channel] and optional [app], or null when none applies. */
    fun resolvedVersion(
        channel: String = DatasetDistribution.STABLE_CHANNEL,
        app: String? = null,
    ): DatasetVersion? {
        val number = distribution.resolveVersion(channel = channel, app = app, fallbackCurrent = current)
            ?: return null
        return version(number)
    }

    /** The published [version], or null when there is none. */
    fun version(version: Int): DatasetVersion? = versions.firstOrNull { it.artifact.version == version }

    /** The version a publication creates next. */
    fun nextVersion(): Int = (versions.maxOfOrNull { it.artifact.version } ?: 0) + 1

    /** Whether the dataset exists: it was drafted. */
    val exists: Boolean get() = name.isNotEmpty()

    fun onSourcing(event: DatasetDrafted) {
        context = event.context
        name = event.name
        title = event.title
        definition = event.definition
        sources = event.sources
        status = DatasetStatus.DRAFT
    }

    fun onSourcing(event: DatasetRevised) {
        title = event.title
        definition = event.definition
        sources = event.sources
        requested = null
        requestReasons = emptyList()
    }

    fun onSourcing(event: DatasetPublished) {
        versions = versions + DatasetVersion(event.artifact, event.definition)
        current = event.artifact.version
        status = DatasetStatus.PUBLISHED
        dropped = false
        requested = null
        requestReasons = emptyList()
        problems = emptyList()
        stillServing = false
    }

    fun onSourcing(event: DatasetRolledBack) {
        current = event.version
        status = DatasetStatus.PUBLISHED
        dropped = false
        problems = emptyList()
        stillServing = false
    }

    fun onSourcing(event: DatasetNeedsRevision) {
        status = DatasetStatus.NEEDS_REVISION
        problems = event.problems
        stillServing = event.serving
    }

    fun onSourcing(@Suppress("UNUSED_PARAMETER") event: DatasetRevisionCleared) {
        status = DatasetStatus.PUBLISHED
        problems = emptyList()
        stillServing = false
    }

    fun onSourcing(event: DatasetPublicationRequested) {
        requested = event.definition
        requestReasons = event.reasons
    }

    fun onSourcing(@Suppress("UNUSED_PARAMETER") event: DatasetPublicationRefused) {
        requested = null
        requestReasons = emptyList()
    }

    fun onSourcing(@Suppress("UNUSED_PARAMETER") event: DatasetRetired) {
        status = DatasetStatus.RETIRED
    }

    fun onSourcing(@Suppress("UNUSED_PARAMETER") event: DatasetViewsDropped) {
        dropped = true
    }

    fun onSourcing(event: DatasetDistributionConfigured) {
        distribution = event.distribution
    }

    fun onSourcing(event: DatasetChannelPromoted) {
        distribution = distribution.copy(
            channels = distribution.channels + (event.channel to event.version),
        )
    }

    /**
     * The artifact queries read on the catalog's default (`stable`) channel, or null when none is published or it is not
     * served ([serves]).
     */
    fun serving(): DatasetArtifact? = resolvedVersion(DatasetDistribution.STABLE_CHANNEL)?.artifact?.takeIf(::serves)

    /**
     * Whether queries read [artifact] where a channel or an application gets it: not of a dataset that is retired, or
     * needs revision and serves its published version no more ([stillServing]), nor one that does not say which types
     * its source columns had ([UNRECORDED]), whichever they have now.
     */
    fun serves(artifact: DatasetArtifact): Boolean = artifact.sourceColumns != null &&
        (status == DatasetStatus.PUBLISHED || status == DatasetStatus.NEEDS_REVISION && stillServing)

    /** Why queries do not read [artifact], which [serves] refuses. */
    fun problemsOf(artifact: DatasetArtifact): List<String> =
        if (artifact.sourceColumns == null) listOf("$UNRECORDED $PUBLISH_AGAIN") else problems
}

/** Why no query reads a version without [DatasetArtifact.sourceColumns], the ones an earlier release candidate published. */
internal const val UNRECORDED: String = "It was published before a version recorded the types of the source columns it reads."

/** What to do of a dataset whose version is served no more for the types of its source columns; it mends no pin to it. */
internal const val PUBLISH_AGAIN: String = "Publish the dataset again."

/** The versions [distribution]'s channels and app overrides give. */
internal fun pinnedVersions(distribution: DatasetDistribution): Set<Int> =
    (distribution.channels.values + distribution.appOverrides.values).toSet()
