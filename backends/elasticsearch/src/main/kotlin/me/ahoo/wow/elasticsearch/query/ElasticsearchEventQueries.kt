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

package me.ahoo.wow.elasticsearch.query

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import kotlinx.coroutines.delay
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventDocuments
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapter
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.store.StoreQueryBindings
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.sink.SinkCheckpoints
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * The `events` queries of one Elasticsearch store: each aggregate type's backend
 * over the events index its event search Sink writes ([ElasticsearchNames.events]), one record per stream as stored.
 * The filters, sorts, pages and aggregations are the snapshot queries' ([ElasticsearchQueryBackend]); an event
 * condition is a `nested` query on `events`, an expanded aggregation a `nested` aggregation.
 *
 * Under the store's `ddl=auto` the fields of the events' bodies are mapped from their schemas as the aggregate's
 * schema is first loaded ([ElasticsearchPayload.EventBodies]): a field the events declare alike is mapped once, one
 * they declare with different types is not. So are the access attributes, the declared ones by their kinds and the
 * built-in owner and space as strings ([ElasticsearchPayload.Access]). Fields beyond the index's field limit fail the
 * load, and so every query of the type, until the limit is raised ([ElasticsearchFieldBudget]). Under `validate` and
 * `none` nothing is mapped, and a load warns once of the access attributes an index lacks
 * ([ElasticsearchStateMappings.warnUnmappedAccess]). A field the index maps otherwise is logged under `auto` and
 * `validate`. The index itself is the Sink's to create: before its first write every query answers nothing.
 */
internal class ElasticsearchEventQueries(
    private val client: ElasticsearchAsyncClient,
    private val names: ElasticsearchNames,
    private val indexDdl: Ddl = Ddl.AUTO,
    /** How many documents a second a mapping's rewrite indexes again ([ElasticsearchStateMappings.rewrite]). */
    rewriteRate: Int = ElasticsearchStateMappings.DEFAULT_REWRITE_RATE,
    /** The store's name, logged when a removed events index is refused. */
    private val store: String = ElasticsearchStoreProvider.TYPE,
    /** Host checkpoint lookup; null outside a host, where missing indices stay empty. */
    private val sinkCheckpoints: SinkCheckpoints? = null,
    /** Times the looks at a rewrite's task ([ElasticsearchStateMappings]); a test passes one it moves. */
    timeSource: TimeSource = TimeSource.Monotonic,
    /** Waits out this node's claim on a rewrite ([ElasticsearchStateMappings]); a test passes one that does not wait. */
    rewritePause: suspend (Duration) -> Unit = { delay(it) },
) : StoreQueryBindings {
    private val mappingResolver = ElasticsearchIndexMappingResolver(
        client,
        expectedLayout = ElasticsearchEventIndex.KIND to ElasticsearchEventIndex.FORMAT,
    ) { ElasticsearchEventIndex.typeMapping() }
    private val mappings = ElasticsearchStateMappings(
        client,
        mappingResolver,
        ElasticsearchPayload.EventBodies,
        ElasticsearchPayload.Access(EventStreamFields.ACCESS),
        rewriteRate = rewriteRate,
        timeSource = timeSource,
        rewritePause = rewritePause,
    )
    private val bindings = ConcurrentHashMap<AggregateType, QueryBackendBinding<QueryBackend>>()

    override fun binding(key: AggregateType): QueryBackendBinding<QueryBackend> = bindings.computeIfAbsent(key, ::bind)

    private fun bind(type: AggregateType): QueryBackendBinding<QueryBackend> {
        val index = names.events(type.context, type.name)
        return QueryBackendBinding(
            ElasticsearchQueryBackend(
                QueryModelRef.Events(type),
                client,
                index,
                StreamDocuments,
                before = { mappings.follow(index) },
                freshness = { mappings.freshness(index).also { if (it != null) mappings.follow(index) } },
            ) {
                // An events index missing under an advanced sink checkpoint (or on a node without the sink) was
                // removed: refused with 409 under every DDL mode (none included), never answered as empty.
                val checkpoints = sinkCheckpoints ?: return@ElasticsearchQueryBackend
                val running = checkpoints.processorOf(type, ElasticsearchStoreProvider.TYPE)
                if (running == null || checkpoints.hasAdvanced(type, running)) {
                    throw QueryDatasetUnavailableException.eventsRemoved(type, store)
                }
            },
            ElasticsearchQuerySchemaAdapter(index, mappingResolver, QueryModel.EVENTS) { logical ->
                val read = if (indexDdl.checks) {
                    mappings.load(index, logical, indexDdl.creates)
                } else {
                    mappings.observe(index)
                }
                if (!indexDdl.creates) mappings.warnUnmappedAccess(index, logical, QueryModel.EVENTS.toString())
                read
            },
        )
    }

    /** The stream documents as stream records. */
    private object StreamDocuments : ElasticsearchQueryDocuments {
        override val payload: String = ElasticsearchEventDocuments.EVENTS

        override fun record(source: ObjectNode): ObjectNode = ElasticsearchEventDocuments.record(source)
    }
}
