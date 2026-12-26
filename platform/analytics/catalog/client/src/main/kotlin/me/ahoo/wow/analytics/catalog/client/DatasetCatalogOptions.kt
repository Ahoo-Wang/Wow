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

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.config.WowConfigurationException
import java.nio.file.Path
import java.time.Duration

/** The checked settings of a node's [DatasetCatalogSubscriber]. */
internal data class DatasetCatalogOptions(
    val endpoint: String,
    val app: String? = null,
    val contexts: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val channel: String = DatasetCatalogProperties.DEFAULT_CHANNEL,
    val pollInterval: Duration = DatasetCatalogProperties.DEFAULT_POLL_INTERVAL,
    val reconcileInterval: Duration = DatasetCatalogProperties.DEFAULT_RECONCILE_INTERVAL,
    val requestTimeout: Duration = DatasetCatalogProperties.DEFAULT_REQUEST_TIMEOUT,
    val lkgPath: Path? = null,
    val precedence: DatasetPrecedence = DatasetPrecedence.FILE_FIRST,
    val headers: Map<String, String> = emptyMap(),
) {
    companion object {
        private val CHANNEL_NAME = Regex("[A-Za-z][A-Za-z0-9_-]*")

        /** The settings [properties] give, or a [WowConfigurationException] naming the key that cannot be. */
        fun from(properties: DatasetCatalogProperties): DatasetCatalogOptions {
            val catalog = properties.catalog
            val endpoint = catalog.endpoint?.trim()?.takeIf(String::isNotEmpty)
                ?: refuse(
                    "endpoint",
                    catalog.endpoint,
                    "must not be blank when catalog subscription is enabled",
                    "Set ${DatasetCatalogProperties.CATALOG_PREFIX}.endpoint to the analytics catalog base URL.",
                )
            val channel = catalog.channel.trim()
            if (!CHANNEL_NAME.matches(channel)) {
                refuse(
                    "channel",
                    catalog.channel,
                    "must match ${CHANNEL_NAME.pattern}",
                    "Set ${DatasetCatalogProperties.CATALOG_PREFIX}.channel to a channel name " +
                        "(for example, '${DatasetCatalogProperties.DEFAULT_CHANNEL}').",
                )
            }
            requirePositive("poll-interval", catalog.pollInterval)
            requirePositive("request-timeout", catalog.requestTimeout)
            if (catalog.reconcileInterval.isNegative) {
                refuse(
                    "reconcile-interval",
                    catalog.reconcileInterval,
                    "must not be negative",
                    "Set ${DatasetCatalogProperties.CATALOG_PREFIX}.reconcile-interval to a positive duration, or 0.",
                )
            }
            return DatasetCatalogOptions(
                endpoint = endpoint,
                app = catalog.app,
                contexts = catalog.contexts.toList(),
                tags = catalog.tags.toList(),
                channel = channel,
                pollInterval = catalog.pollInterval,
                reconcileInterval = catalog.reconcileInterval,
                requestTimeout = catalog.requestTimeout,
                lkgPath = catalog.lkgPath?.trim()?.takeIf(String::isNotEmpty)?.let(Path::of),
                precedence = properties.precedence,
                headers = LinkedHashMap(catalog.headers),
            )
        }

        private fun requirePositive(name: String, value: Duration) {
            if (value.isZero || value.isNegative) {
                refuse(
                    name,
                    value,
                    "must be positive",
                    "Set ${DatasetCatalogProperties.CATALOG_PREFIX}.$name to a positive duration.",
                )
            }
        }

        private fun refuse(name: String, value: Any?, problem: String, fix: String): Nothing {
            val key = "${DatasetCatalogProperties.CATALOG_PREFIX}.$name"
            throw WowConfigurationException(key, value, "$key $problem.", fix)
        }
    }
}
