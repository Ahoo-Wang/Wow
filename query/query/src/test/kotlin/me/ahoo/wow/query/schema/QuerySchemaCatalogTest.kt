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

package me.ahoo.wow.query.schema

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.read.DatasetName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger

class QuerySchemaCatalogTest {
    private val order = AggregateType("example", "order")
    private val cart = AggregateType("example", "cart")
    private val exact = setOf(QueryCapability.EXACT_MATCH)
    private val sortable = setOf(QueryCapability.EXACT_MATCH, QueryCapability.SORT)

    @Test
    fun `a model without a backend is unavailable, whatever its aggregate`() {
        runTest {
            val catalog = QuerySchemaCatalog(
                storages = QueryStorageLocator { ref ->
                    if (ref is QueryModelRef.Snapshot && ref.type in setOf(order, cart)) {
                        SequenceStorage(exact)
                    } else {
                        null
                    }
                },
            )
            catalog.schema(QueryModelRef.Snapshot(cart)).model.assert().isEqualTo(QueryModel.SNAPSHOT)

            val unavailable = AggregateType("example", "audit")
            assertThrows<QuerySchemaUnavailableException> { catalog.schema(QueryModelRef.Snapshot(unavailable)) }
                .message.assert().isEqualTo("No query backend is configured for [$unavailable].")
            val datasetOrder = DatasetName.of("example", "order")
            assertThrows<QuerySchemaUnavailableException> { catalog.schema(QueryModelRef.Dataset(datasetOrder)) }
                .message.assert().isEqualTo("No query backend is configured for [$datasetOrder].")
        }
    }

    @Test
    fun `a catalog without backends serves no model`() {
        runTest {
            val catalog = QuerySchemaCatalog(aggregates = listOf(order))

            assertThrows<QuerySchemaUnavailableException> { catalog.schema(QueryModelRef.Snapshot(order)) }
                .message.assert().isEqualTo("No query backend is configured for [example.order].")
            QueryStorageLocator.NONE.storage(QueryModelRef.Snapshot(order)).assert().isNull()
        }
    }

    @Test
    fun `the catalog compiles each model once, from its sources and storage facts`() {
        runTest {
            val storage = SequenceStorage(exact)
            val source = BeanQuerySchemaSource(
                listOf(
                    querySchemaRegistration(QueryModelRef.Snapshot(order)) {
                        field("state.name") { types(QueryValueType.STRING) }
                    },
                ),
            )
            val catalog = QuerySchemaCatalog(snapshots { storage }, QueryModelCompiler.of(listOf(source)))
            val provider = catalog.provider(QueryModelRef.Snapshot(order))
            catalog.provider(QueryModelRef.Snapshot(order)).assert().isSameAs(provider)
            val schema = catalog.schema(QueryModelRef.Snapshot(order))
            schema.model.assert().isEqualTo(QueryModel.SNAPSHOT)
            schema.field(QueryField("aggregateId"))!!.capabilities.assert().isEqualTo(exact)
            schema.field(QueryField("state.name"))!!.capabilities.assert().isEqualTo(exact)
            catalog.schema(QueryModelRef.Snapshot(order)).assert().isSameAs(schema)
            storage.loads.get().assert().isOne()
            // The default compiler merges no declarations beyond the system fields.
            QuerySchemaCatalog(snapshots { SequenceStorage(exact) }).schema(QueryModelRef.Snapshot(cart))
                .field(QueryField("state.name")).assert().isNull()
        }
    }

    @Test
    fun `a schema follows its storage as it was at the first schema(), and a fact changed after it is not seen`() {
        runTest {
            // The storage would sort as well from its second read on: an index added after the node started.
            val storage = SequenceStorage(exact, sortable)
            val catalog = QuerySchemaCatalog(snapshots { storage })
            val schema = catalog.schema(QueryModelRef.Snapshot(order))
            repeat(3) {
                catalog.schema(QueryModelRef.Snapshot(order)).assert().isSameAs(schema)
                catalog.provider(QueryModelRef.Snapshot(order)).schema().assert().isSameAs(schema)
            }
            schema.field(QueryField("aggregateId"))!!.capabilities.assert().isEqualTo(exact)
            storage.loads.get().assert().isOne()
        }
    }

    private fun snapshots(storage: () -> QueryStorageAdapter) = QueryStorageLocator { ref ->
        if (ref.model == QueryModel.SNAPSHOT) storage() else null
    }

    /** Reports the capabilities of [sequence] in turn, one set per read, every path granted them. */
    private class SequenceStorage(private vararg val sequence: Set<QueryCapability>) : QueryStorageAdapter {
        val loads = AtomicInteger()

        override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
            val next = sequence[loads.getAndIncrement().coerceAtMost(sequence.size - 1)]
            return QueryStorageFacts(
                logicalSchema.values.keys.filter { it.segments.isNotEmpty() }.associateWith { path ->
                    QueryValueBindings(next.associateWith { QueryFieldBindingTemplate(path, null) }, path, path)
                },
            )
        }
    }
}
