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

import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetChannelPromoted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionTargets
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationNotification
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRetired
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRevisionCleared
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRolledBack
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.api.annotation.OnEvent
import me.ahoo.wow.api.annotation.Reactor
import me.ahoo.wow.api.subscribe.StateTypedEvent

/** Internal signal emitted when a dataset's published state or distribution changes. */
data class DatasetPublicationSignal(
    val notification: DatasetPublicationNotification,
    val targets: DatasetDistributionTargets,
)

/** Port for broadcasting dataset publication change notifications to connected SSE subscribers. */
fun interface DatasetPublicationNotifier {
    suspend fun notify(signal: DatasetPublicationSignal)

    companion object {
        val NONE: DatasetPublicationNotifier = DatasetPublicationNotifier {}
    }
}

/**
 * Broadcasts minimal publication change notifications whenever a dataset is published, rolled back, retired, marked
 * needing revision, cleared, or its distribution/channels change, powering SSE Pull-on-Notify.
 */
@Reactor
class DatasetPublicationNotifierReactor(
    private val notifier: DatasetPublicationNotifier,
) {
    @OnEvent
    suspend fun onPublished(event: StateTypedEvent<DatasetState, DatasetPublished>) {
        notifyChannels(event.state, event.event.artifact.version)
    }

    @OnEvent
    suspend fun onRolledBack(event: StateTypedEvent<DatasetState, DatasetRolledBack>) {
        notifyChannels(event.state, event.event.version)
    }

    @OnEvent
    suspend fun onRetired(event: StateTypedEvent<DatasetState, DatasetRetired>) {
        notifyChannels(event.state, event.event.version)
    }

    @OnEvent
    suspend fun onNeedsRevision(event: StateTypedEvent<DatasetState, DatasetNeedsRevision>) {
        notifyChannels(event.state, event.state.current)
    }

    @OnEvent
    suspend fun onRevisionCleared(event: StateTypedEvent<DatasetState, DatasetRevisionCleared>) {
        notifyChannels(event.state, event.event.version)
    }

    @OnEvent
    suspend fun onChannelPromoted(event: StateTypedEvent<DatasetState, DatasetChannelPromoted>) {
        val state = event.state
        val name = AnalyticsCatalogContext.datasetIdOf(state.context, state.name)
        notifier.notify(
            DatasetPublicationSignal(
                notification = DatasetPublicationNotification(
                    name = name,
                    channel = event.event.channel,
                    catalogVersion = event.event.version,
                    status = state.status,
                ),
                targets = state.distribution.targets,
            ),
        )
    }

    @OnEvent
    suspend fun onDistributionConfigured(event: StateTypedEvent<DatasetState, DatasetDistributionConfigured>) {
        val state = event.state
        if (state.status == DatasetStatus.DRAFT) return
        notifyChannels(state, state.current)
    }

    private suspend fun notifyChannels(state: DatasetState, fallbackVersion: Int) {
        val name = AnalyticsCatalogContext.datasetIdOf(state.context, state.name)
        val channels = linkedSetOf(DatasetDistribution.STABLE_CHANNEL)
        channels.addAll(state.distribution.channels.keys)
        for (channel in channels) {
            val version = state.distribution.resolveVersion(channel = channel, fallbackCurrent = fallbackVersion)
                ?: fallbackVersion
            notifier.notify(
                DatasetPublicationSignal(
                    notification = DatasetPublicationNotification(
                        name = name,
                        channel = channel,
                        catalogVersion = version,
                        status = state.status,
                    ),
                    targets = state.distribution.targets,
                ),
            )
        }
    }
}
