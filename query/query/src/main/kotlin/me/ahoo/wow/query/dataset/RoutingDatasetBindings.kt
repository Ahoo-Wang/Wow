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

package me.ahoo.wow.query.dataset

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.spi.Closing

/**
 * Multi-backend dataset bindings router: dispatches each [QueryDataset] to the [QueryBindings] matching its optional
 * `storage.backend` key (zero-config when omitted and exactly one provider is registered; refuses unknown backends or
 * omitted `storage.backend` when multiple providers are registered), strips the reserved `backend` key before
 * delegating, and forwards [QueryDatasetSources] lineage lookups.
 */
@InternalWowApi
@OptIn(ExperimentalWowApi::class, WowSpi::class)
open class RoutingDatasetBindings internal constructor(
    val providers: Map<String, QueryBindings<QueryDataset>>,
) : QueryBindings<QueryDataset>, QueryDatasetSources {
    init {
        require(providers.isNotEmpty()) { "RoutingDatasetBindings requires at least one provider." }
    }

    /** Returns the delegate bindings registered for [type], or `null` when none is registered. */
    fun provider(type: String): QueryBindings<QueryDataset>? = providers[type]

    override fun binding(key: QueryDataset): QueryBackendBinding<QueryBackend>? =
        resolve(key).binding(key.withoutStorageBackend())

    override fun forget(key: QueryDataset) {
        val backend = key.backend
        val stripped = key.withoutStorageBackend()
        if (backend != null) {
            providers[backend]?.forget(stripped)
            return
        }
        if (providers.size == 1) {
            providers.values.single().forget(stripped)
        } else {
            providers.values.forEach { it.forget(stripped) }
        }
    }

    override fun sourceOf(dataset: QueryDataset): QueryDatasetSource? {
        val target = resolve(dataset) as? QueryDatasetSources ?: return null
        return target.sourceOf(dataset.withoutStorageBackend())
    }

    private fun resolve(dataset: QueryDataset): QueryBindings<QueryDataset> {
        val backend = dataset.backend
        if (backend != null) {
            return requireNotNull(providers[backend]) {
                "Dataset [${dataset.name}] requests unknown dataset backend [$backend]; " +
                    "available backends: ${providers.keys.sorted()}."
            }
        }
        if (providers.size == 1) {
            return providers.values.single()
        }
        throw IllegalArgumentException(
            "Dataset [${dataset.name}] must declare storage.${QueryDataset.STORAGE_BACKEND} when multiple dataset " +
                "backends are available: ${providers.keys.sorted()}.",
        )
    }

    private class Closeable(
        providers: Map<String, QueryBindings<QueryDataset>>,
        private val closeables: List<AutoCloseable>,
    ) : RoutingDatasetBindings(providers), AutoCloseable {
        override fun close() {
            Closing.inReverse(closeables)
        }
    }

    @InternalWowApi
    companion object {
        /**
         * Wraps [providers] in a [RoutingDatasetBindings]; returns an [AutoCloseable] subtype if and only if at least
         * one provider implements [AutoCloseable], closing those providers in reverse registration order.
         */
        @JvmStatic
        fun of(providers: Map<String, QueryBindings<QueryDataset>>): RoutingDatasetBindings {
            val copy = LinkedHashMap(providers)
            val closeables = copy.values.filterIsInstance<AutoCloseable>()
            return if (closeables.isEmpty()) {
                RoutingDatasetBindings(copy)
            } else {
                Closeable(copy, closeables)
            }
        }
    }
}
