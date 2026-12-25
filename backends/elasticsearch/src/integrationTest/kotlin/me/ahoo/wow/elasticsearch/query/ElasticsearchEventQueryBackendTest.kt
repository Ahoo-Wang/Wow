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

import co.elastic.clients.elasticsearch._types.Refresh
import kotlinx.coroutines.future.await
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventDocuments
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventSinks
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.tck.EventQueryBackendSpec
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.TransportCodec
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import tools.jackson.databind.node.ObjectNode

/**
 * The events backend contract against Elasticsearch (decision D235): each test's fresh context is a fresh events
 * index, written by the event search Sink once its body fields are mapped from the test Manifest's event schemas (as
 * the aggregate's schema maps them when it is first loaded).
 */
class ElasticsearchEventQueryBackendTest : EventQueryBackendSpec() {
    override val matrixColumn: String = "elasticsearch"

    private val queries = ElasticsearchEventQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)

    override suspend fun store(streams: List<Append>) {
        val sink = ElasticsearchEventSinks.of(ElasticsearchFixture.store()).sinkOf(type.context, type.name)
        sink.prepare()
        QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
            .compile(QuerySchemaContext(type, QueryModel.EVENTS), binding(type).storage)
            .schema()
        val (stamped, unstamped) = streams.partition { it.stream.access != null }
        sink.write(stamped.map { recordOf(it.stream, it.transport) })
        // A stream not stamped stands for a document indexed before the index learned the access attributes.
        val index = ElasticsearchFixture.names.events(type.context, type.name)
        unstamped.forEach { entry ->
            val stream = entry.stream
            val document = ElasticsearchEventDocuments.document(recordOf(stream, entry.transport))
            document.remove(EventStreamFields.ACCESS)
            document.remove(ElasticsearchEventIndex.ACCESS_VERSION)
            document.remove(ElasticsearchEventIndex.ACCESS_AS_OF_EPOCH)
            ElasticsearchFixture.client.index<ObjectNode> {
                it.index(index).id(ElasticsearchNames.streamId(stream.ref, stream.version)).document(document)
                    .refresh(Refresh.True)
            }.await()
        }
    }

    override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> = queries.binding(type)

    override suspend fun stamp(
        ref: AggregateRef,
        access: Map<String, Any?>,
        asOf: Int,
        from: Int,
        until: Int,
    ): Boolean {
        ElasticsearchEventSinks.of(ElasticsearchFixture.store()).sinkOf(type.context, type.name)
            .stamp(AccessStamp(ref, access, asOf, epoch = 0, from = from, until = until))
        return true
    }

    companion object {
        /** [stream] as the sink subscription hands it to a Sink, with the [transport] appended beside it. */
        fun recordOf(stream: EventStreamRecord, transport: ByteArray? = null): StateEventRecord = StateEventRecord.of(
            stream.ref,
            stream.version,
            commandId = stream.commandId,
            requestId = stream.requestId,
            commandType = stream.commandType,
            commitTime = stream.commitTime,
            events = stream.events.map {
                StateEventPayload.of(it.name, it.revision, WowJson.mapper.readTree(it.body))
            },
            scope = stream.scope,
            operator = stream.operator,
            access = stream.access,
            accessEpoch = stream.accessEpoch,
            transport = transport?.let(TransportCodec::decode),
        )
    }
}
