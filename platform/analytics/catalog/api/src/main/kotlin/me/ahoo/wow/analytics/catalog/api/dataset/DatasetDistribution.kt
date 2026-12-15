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

package me.ahoo.wow.analytics.catalog.api.dataset

/** How a distributed dataset is served to consumers. */
enum class DatasetServingMode {
    /** Queries are served or proxied by the analytics catalog node itself. */
    CATALOG_HOSTED,

    /** Distributed to subscribing host nodes that query the warehouse directly via their own `QueryDatasets`. */
    APP_EMBEDDED,
}

/**
 * Who receives a dataset's publication under OR matching across [apps], [contexts], and [tags];
 * [catalogHosted] controls whether the analytics catalog node itself serves the dataset.
 */
data class DatasetDistributionTargets(
    val apps: Set<String> = emptySet(),
    val contexts: Set<String> = emptySet(),
    val tags: Set<String> = emptySet(),
    val catalogHosted: Boolean = true,
) {
    /**
     * Whether a subscriber with optional [app], hosted [contexts], and domain [tags] matches these targets under OR
     * semantics. When no selector filter is supplied, every dataset matches.
     */
    fun matches(
        app: String? = null,
        contexts: Set<String> = emptySet(),
        tags: Set<String> = emptySet(),
    ): Boolean {
        val normalizedApp = app?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedContexts = contexts.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.toSet()
        val normalizedTags = tags.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.toSet()
        if (normalizedApp == null && normalizedContexts.isEmpty() && normalizedTags.isEmpty()) {
            return true
        }
        return (normalizedApp != null && normalizedApp in apps) ||
            normalizedContexts.any { it in this.contexts } ||
            normalizedTags.any { it in this.tags }
    }
}

/**
 * Distribution policy of a dataset, decoupled from [DatasetDefinition] so changing targets, channels, app overrides or
 * serving mode never recompiles warehouse views.
 *
 * - [targets]: OR-matched selectors (`apps`, `contexts`, `tags`) plus `catalogHosted`.
 * - [channels]: named rollout channels (such as `stable` and `canary`) mapped to compiled dataset version numbers.
 * - [appOverrides]: per-application pinned dataset version numbers taking precedence over [channels].
 * - [servingMode]: whether consumers query via the catalog host or directly from embedded host `QueryDatasets`.
 */
data class DatasetDistribution(
    val targets: DatasetDistributionTargets = DatasetDistributionTargets(),
    val channels: Map<String, Int> = emptyMap(),
    val appOverrides: Map<String, Int> = emptyMap(),
    val servingMode: DatasetServingMode = DatasetServingMode.CATALOG_HOSTED,
) {
    /**
     * Resolves the compiled dataset version for optional [app] on [channel] (defaults to [STABLE_CHANNEL]):
     * 1. [appOverrides]`[app]` takes highest precedence.
     * 2. [channels]`[channel]` when explicitly mapped.
     * 3. [channels]`[STABLE_CHANNEL]` as fallback when [channel] is not [STABLE_CHANNEL].
     * 4. [fallbackCurrent] only when [channels] is empty (no explicit channel pins configured).
     */
    fun resolveVersion(
        channel: String = STABLE_CHANNEL,
        app: String? = null,
        fallbackCurrent: Int? = null,
    ): Int? {
        val normalizedApp = app?.trim()?.takeIf { it.isNotEmpty() }
        normalizedApp?.let { appOverrides[it] }?.let { return it }
        channels[channel]?.let { return it }
        if (channel != STABLE_CHANNEL) {
            channels[STABLE_CHANNEL]?.let { return it }
        }
        return if (channels.isEmpty()) fallbackCurrent?.takeIf { it > 0 } else null
    }

    companion object {
        const val STABLE_CHANNEL: String = "stable"
        const val CANARY_CHANNEL: String = "canary"

        @JvmField
        val DEFAULT: DatasetDistribution = DatasetDistribution()
    }
}
