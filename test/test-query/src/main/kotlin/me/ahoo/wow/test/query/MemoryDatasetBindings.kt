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

package me.ahoo.wow.test.query

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetSources
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory [QueryBindings] and [QueryDatasetSources] backing [MemoryQueries]'s datasets over
 * [InMemoryDatasetStorage], adding provisional cold-start simulation while keeping every read on the real
 * `QueryEngine` and `InMemoryQueryBackend` pipeline.
 */
@OptIn(ExperimentalWowApi::class, InternalWowApi::class, WowSpi::class)
internal class MemoryDatasetBindings(
    val storage: InMemoryDatasetStorage = InMemoryDatasetStorage(),
) : QueryBindings<QueryDataset>,
    QueryDatasetSources by storage {
    private val provisional: MutableSet<DatasetName> = ConcurrentHashMap.newKeySet()

    fun setProvisional(name: DatasetName, value: Boolean) {
        if (value) provisional.add(name) else provisional.remove(name)
    }

    fun isProvisional(name: DatasetName): Boolean = name in provisional

    override fun binding(key: QueryDataset): QueryBackendBinding<QueryBackend>? {
        val base = storage.binding(key) ?: return null
        val name = key.datasetName
        val adapter = object : QueryStorageAdapter {
            override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
                val facts = base.storage.facts(logicalSchema)
                return if (isProvisional(name)) {
                    QueryStorageFacts(
                        bindings = facts.bindings,
                        capabilities = facts.capabilities,
                        fullProjectionAvailable = facts.fullProjectionAvailable,
                        approximateMetrics = facts.approximateMetrics,
                        storage = facts.storage,
                        provisional = true,
                    )
                } else {
                    facts
                }
            }
        }
        return QueryBackendBinding(
            backend = ProvisionalAwareBackend(base.backend) { isProvisional(name) },
            storage = adapter,
        )
    }

    companion object {
        /** The table name [dataset] binds to: its declared `storage.table`, or `{context}.{name}` by default. */
        fun tableOf(dataset: QueryDataset): String =
            dataset.storage.get(InMemoryDatasetStorage.TABLE)?.takeIf { it.isString }?.stringValue()
                ?: dataset.datasetName.toString()

        /** Ensures [dataset] carries an in-memory `storage.table` binding so [InMemoryDatasetStorage] serves it. */
        fun bind(dataset: QueryDataset): QueryDataset {
            val existing = dataset.storage.get(InMemoryDatasetStorage.TABLE)?.takeIf { it.isString }?.stringValue()
            if (existing != null) return dataset
            return QueryDataset(
                name = dataset.name,
                scope = dataset.scope,
                declaration = dataset.declaration,
                identity = dataset.identity,
                eventTime = dataset.eventTime,
                title = dataset.title,
                storage = InMemoryDatasetStorage.binding(tableOf(dataset)),
                unavailable = dataset.unavailable,
                lineage = dataset.lineage,
            )
        }

        /** Converts a seeded row (an [ObjectNode], map, or POJO) to a fresh [ObjectNode]. */
        fun toRow(row: Any): ObjectNode {
            val tree: JsonNode = if (row is ObjectNode) row.deepCopy() else WowJson.mapper.valueToTree(row)
            require(tree is ObjectNode) {
                "A dataset row must serialize to a JSON object, but got ${tree.nodeType} for [$row]."
            }
            return tree
        }
    }
}

@OptIn(WowSpi::class)
private class ProvisionalAwareBackend(
    private val delegate: QueryBackend,
    private val isProvisional: () -> Boolean,
) : QueryBackend {
    override val aggregateType: AggregateType get() = delegate.aggregateType

    override val cursorPositions: CursorPositionCodec get() = delegate.cursorPositions

    override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> =
        if (isProvisional()) emptyFlow() else delegate.stream(query)

    override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage {
        if (!isProvisional()) return delegate.page(query, window)
        return when (window) {
            is PageWindow.Offset -> BackendPage(emptyList(), total = if (window.withTotal) 0L else null)
            is PageWindow.Keyset -> BackendPage(emptyList(), positions = emptyList())
        }
    }

    override suspend fun count(query: AdmittedQuery<CountQuery>): Long =
        if (isProvisional()) 0L else delegate.count(query)

    override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> =
        if (isProvisional()) emptyFlow() else delegate.aggregate(query, window)
}
