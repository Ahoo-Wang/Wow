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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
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

    /** The definition whose publication awaits an approver, its title, and why it does; null when none does. */
    var requested: DatasetDefinition? = null
        private set
    var requestTitle: String? = null
        private set
    var requestReasons: List<DatasetApproval> = emptyList()
        private set

    /** Why the published definition needs revision, while the dataset [DatasetStatus.NEEDS_REVISION]. */
    var problems: List<String> = emptyList()
        private set

    /** Whether a dataset that needs revision still serves its [current] version ([DatasetNeedsRevision.serving]). */
    var stillServing: Boolean = false
        private set

    /**
     * Versions whose warehouse views were dropped after retirement and have not been recreated since. What pins one, or
     * ends a retirement, creates its view first ([DatasetPins]). A dataset that is not retired pins or serves one only
     * while the warehouse refused to make a view again that a drop took as the retirement ended ([DatasetViews]): the
     * recompilation that follows moves the pin, and publishes the [current] version's definition again.
     */
    var droppedVersions: List<Int> = emptyList()
        private set

    /** Whether a retired dataset's current version's view was dropped. */
    val dropped: Boolean get() = status == DatasetStatus.RETIRED && current in droppedVersions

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
        clearRequest()
    }

    fun onSourcing(event: DatasetPublished) {
        versions = versions + DatasetVersion(event.artifact, event.definition)
        current = event.artifact.version
        status = DatasetStatus.PUBLISHED
        if (!event.recompiled) clearRequest()
        problems = emptyList()
        stillServing = false
    }

    fun onSourcing(event: DatasetRolledBack) {
        current = event.version
        status = DatasetStatus.PUBLISHED
        droppedVersions = droppedVersions - event.version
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
        requestTitle = event.title
        requestReasons = event.reasons
    }

    fun onSourcing(@Suppress("UNUSED_PARAMETER") event: DatasetPublicationRefused) {
        clearRequest()
    }

    fun onSourcing(@Suppress("UNUSED_PARAMETER") event: DatasetRetired) {
        status = DatasetStatus.RETIRED
        clearRequest()
    }

    private fun clearRequest() {
        requested = null
        requestTitle = null
        requestReasons = emptyList()
    }

    fun onSourcing(event: DatasetViewsDropped) {
        val views = event.views.toSet()
        val newlyDropped = versions
            .filter { "${it.artifact.database}.${it.artifact.view}" in views }
            .map { it.artifact.version }
        droppedVersions = (droppedVersions + newlyDropped).distinct().sorted()
    }

    /**
     * The views of the versions it pins are there, unless the dataset is retired: its pins are then given none yet. It
     * says nothing of the [current] one's, which a recompilation moves pins to without asking for its view.
     */
    fun onSourcing(event: DatasetDistributionConfigured) {
        distribution = event.distribution
        if (status == DatasetStatus.RETIRED) return
        droppedVersions = droppedVersions - (pinnedVersions(event.distribution) - current)
    }

    /** [DatasetChannelPromoted.version]'s view is there: a retired dataset promotes none. */
    fun onSourcing(event: DatasetChannelPromoted) {
        distribution = distribution.copy(
            channels = distribution.channels + (event.channel to event.version),
        )
        droppedVersions = droppedVersions - event.version
    }

    /**
     * The artifact queries read on the catalog's default (`stable`) channel, or null when none is published or it is not
     * served ([serves]).
     */
    fun serving(): DatasetArtifact? =
        resolvedVersion(DatasetDistribution.STABLE_CHANNEL)?.artifact?.takeIf { serves(it.version) }

    /**
     * Whether queries read [version] where a channel or an override gives it. A dataset that is a draft or retired
     * serves none. One that needs revision says so of its [current] version alone, which stops when [stillServing] is
     * false. Another version goes on: the recompilation that stops the current one moves every pin off a version that
     * may be served no more ([DatasetPins.held]).
     */
    fun serves(version: Int): Boolean =
        status == DatasetStatus.PUBLISHED ||
            status == DatasetStatus.NEEDS_REVISION && (stillServing || version != current)
}

/** What to do of a dataset whose version is served no more for the types of its source columns; it mends no pin to it. */
internal const val PUBLISH_AGAIN: String = "Publish the dataset again."

/** The versions [distribution]'s channels and app overrides give. */
internal fun pinnedVersions(distribution: DatasetDistribution): Set<Int> =
    (distribution.channels.values + distribution.appOverrides.values).toSet()
