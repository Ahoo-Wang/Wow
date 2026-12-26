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

package me.ahoo.wow.elasticsearch.query.schema

import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.elasticsearch.query.ElasticsearchIndexMapping
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import org.junit.jupiter.api.Test
import java.io.StringReader

/**
 * No query of the `events` model is ordered by relevance (#7300): the model binds no field to one of Elasticsearch's
 * metadata fields (`_score`, `_doc`, `_shard_doc`), the only fields its adapter lets a sort read a score by, even when
 * an event's body names them. So the searches of several body paths that admission splits by the events declaring
 * them (`DeclaredBodies`) order nothing differently than the one search they came from.
 */
class ElasticsearchEventsRelevanceTest {
    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                TYPE.context,
                aggregates = listOf(
                    AggregateManifest(
                        TYPE.name,
                        state = StateManifest(Manifest.schemaRef("Order")),
                        events = listOf(EventManifest("Noted", schema = Manifest.schemaRef("Noted"))),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "Order" to mapOf("type" to "object"),
            "Noted" to mapOf(
                "type" to "object",
                "properties" to (METADATA + "note").associateWith { TEXT },
            ),
        ),
    )

    private fun schema(): QueryModelSchema = runBlocking {
        val schemas = EventsQuerySchemas(manifest)
        val properties = (METADATA + "note").joinToString(",") {
            """"$it": { "type": "keyword", "fields": { "text": { "type": "text" } } }"""
        }
        val index = ElasticsearchEventIndex.MAPPINGS
            .replace(UNMAPPED_BODY, """"body": { "type": "object", "dynamic": false, "properties": { $properties } }""")
        check(index != ElasticsearchEventIndex.MAPPINGS) { "The event index no longer maps a body as expected" }
        val mapping = ElasticsearchIndexMapping.from("index", TypeMapping.of { it.withJson(StringReader(index)) })
        val storage = object : QueryStorageAdapter {
            override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts =
                ElasticsearchQuerySchemaAdapter.facts(logicalSchema, mapping, QueryModel.EVENTS)
        }
        DefaultQueryModelSchemaProvider(
            QuerySchemaContext(QueryModelRef.Events(TYPE)),
            listOf(schemas),
            schemas.adapter(TYPE, storage),
            profile = schemas.profile(TYPE),
        ).schema()
    }

    @Test
    fun `the events model binds no field to a metadata field, an event body's own included`() {
        val schema = schema()
        val physical: List<String> = schema.bindings.values.flatMap { it.bindings.values }.map { binding ->
            binding.physicalPath.segments.filterIsInstance<QueryPathSegment.Property>().joinToString(".") { it.name }
        }
        // The body's paths are bound, under the body: the premise is not held by an empty schema.
        physical.assert().contains("events.body.note").doesNotContainAnyElementsOf(METADATA)
        physical.filter { it.substringAfterLast('.') in METADATA }.forEach { it.assert().startsWith("events.body.") }
        METADATA.forEach { field ->
            val sorted = ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField(field), Sort.Direction.DESC)))
            runCatching { QueryAdmission.Trusted.list(sorted, schema) }.isFailure.assert().describedAs(field).isTrue()
        }
    }

    private companion object {
        val TYPE = AggregateType("sales", "order")
        val METADATA = listOf("_score", "_doc", "_shard_doc")
        const val UNMAPPED_BODY = """"body": { "type": "object", "dynamic": false }"""

        /** A string searched by words: `x-wow-text`. */
        val TEXT = mapOf("type" to "string", "x-wow-text" to emptyMap<String, Any?>())
    }
}
