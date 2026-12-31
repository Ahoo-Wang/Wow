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

import co.elastic.clients.elasticsearch._types.mapping.Property
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventSinks
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.policy.AccessFilters
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.store.facet
import org.junit.jupiter.api.Test

/**
 * The events indices beyond the contract: the body and access mappings, the DDL modes, an index the Sink has not created
 * yet.
 */
class ElasticsearchEventQueriesTest {
    private val type = AggregateType(ElasticsearchFixture.newContext(), "order")
    private val index = ElasticsearchFixture.names.events(type.context, type.name)

    /** An `Int`, as the build writes its schema. */
    private val int = mapOf("type" to "integer", "format" to "int32")

    /**
     * Two events that declare `tags` and `detail` alike in kind, and `kind` with different types; an access attribute of
     * each kind.
     */
    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                type.context,
                aggregates = listOf(
                    AggregateManifest(
                        type.name,
                        state = StateManifest("#/\$defs/t.State"),
                        events = listOf(
                            EventManifest("Tagged", schema = "#/\$defs/t.Tagged"),
                            EventManifest("Retagged", schema = "#/\$defs/t.Retagged"),
                        ),
                        access = listOf(
                            AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING),
                            AccessAttributeManifest("sharedWith", AccessAttributeManifest.Type.STRING, multiple = true),
                            AccessAttributeManifest("pages", AccessAttributeManifest.Type.INTEGER),
                            AccessAttributeManifest("published", AccessAttributeManifest.Type.BOOLEAN),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "t.State" to mapOf("type" to "object"),
            "t.Tagged" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "tags" to mapOf("type" to "array", "description" to "a", "items" to mapOf("type" to "string")),
                    "detail" to mapOf("type" to "object", "properties" to mapOf("x" to int)),
                    "kind" to mapOf("type" to "string"),
                ),
            ),
            "t.Retagged" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "tags" to mapOf("type" to "array", "description" to "b", "items" to mapOf("type" to "string")),
                    "detail" to mapOf("type" to "object", "properties" to mapOf("y" to mapOf("type" to "string"))),
                    "kind" to int,
                ),
            ),
        ),
    )

    private fun schema(
        queries: ElasticsearchEventQueries,
        manifest: Manifest = this.manifest,
    ): QueryModelSchema = runBlocking {
        QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
            .compile(QuerySchemaContext(QueryModelRef.Events(type)), queries.binding(type).storage)
            .schema()
    }

    private suspend fun fields() = ElasticsearchIndexMappingResolver(ElasticsearchFixture.client).refresh(index).fields

    private suspend fun createIndex() {
        ElasticsearchEventSinks.of(ElasticsearchFixture.store()).sinkOf(type.context, type.name).prepare()
    }

    @Test
    fun `the events' body fields are mapped once each, those of different types not at all`(): Unit = runBlocking {
        createIndex()
        schema(ElasticsearchEventQueries(ElasticsearchFixture.client, ElasticsearchFixture.names))
        val fields = fields()
        fields.getValue("events").kind.assert().isEqualTo(Property.Kind.Nested)
        fields.getValue("events.body.tags").kind.assert().isEqualTo(Property.Kind.Keyword)
        fields.getValue("events.body.detail.x").kind.assert().isEqualTo(Property.Kind.Long)
        fields.getValue("events.body.detail.y").kind.assert().isEqualTo(Property.Kind.Keyword)
        fields.containsKey("events.body.kind").assert().isFalse()
    }

    @Test
    fun `the events queries go on once body fields became objects, those fields and what is below them left out`():
        Unit = runBlocking {
        // #10644: an earlier release's nodes mapped the values, and its sink wrote them.
        val sink = ElasticsearchEventSinks.of(ElasticsearchFixture.store()).sinkOf(type.context, type.name)
        sink.prepare()
        val text = mapOf("type" to "string")
        val map = mapOf("type" to "object", "additionalProperties" to text)
        schema(
            ElasticsearchEventQueries(ElasticsearchFixture.client, ElasticsearchFixture.names),
            moved("address" to text, "amount" to int, "labels" to map),
        )
        sink.write(listOf(moved("o1", """{"address":"Main St 1","amount":5,"labels":{"k":"v"}}""")))
        // The next release makes each an object and adds a field: its node loads the schema at its first events query.
        val queries = ElasticsearchEventQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)
        val city = mapOf("type" to "object", "properties" to mapOf("city" to text))
        val schema = schema(queries, moved("address" to city, "amount" to city, "labels" to city, "note" to text))
        val kinds = fields().filterKeys { it.startsWith("events.body.") }.mapValues { it.value.kind }
        kinds.assert().isEqualTo(
            mapOf(
                "events.body.address" to Property.Kind.Keyword,
                "events.body.amount" to Property.Kind.Long,
                "events.body.labels" to Property.Kind.Flattened,
                "events.body.note" to Property.Kind.Keyword,
            ),
        )
        sink.write(listOf(moved("o2", """{"note":"new"}""")))
        suspend fun ids(filter: FilterExpression) = queries.binding(type).backend
            .list(QueryAdmission.Trusted.list(ListQuery(filter), schema)).toList()
            .map { it.path(EventStreamFields.AGGREGATE_ID).stringValue() }
        // On system fields alone, and on the new field.
        ids(EqualFilter(QueryField(EventStreamFields.AGGREGATE_ID), "o1")).assert().containsExactly("o1")
        ids(ElementMatchFilter(QueryField(EventStreamFields.EVENTS), EqualFilter(QueryField("body.note"), "new")))
            .assert().containsExactly("o2")
        // A commit of the new shape is refused, which parks its aggregate: only a new index takes it.
        listOf("address", "amount").forEach { field ->
            assertThrownBy<StorageRefusedException> {
                runBlocking { sink.write(listOf(moved("o3", """{"$field":{"city":"Basel"}}"""))) }
            }
        }
    }

    /** A Manifest whose one event, `Moved`, declares [properties]. */
    private fun moved(vararg properties: Pair<String, Any>) = Manifest(
        contexts = listOf(
            ContextManifest(
                type.context,
                aggregates = listOf(
                    AggregateManifest(
                        type.name,
                        state = StateManifest("#/\$defs/t.State"),
                        events = listOf(EventManifest("Moved", schema = "#/\$defs/t.Moved")),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "t.State" to mapOf("type" to "object"),
            "t.Moved" to mapOf("type" to "object", "properties" to mapOf(*properties)),
        ),
    )

    /** The first commit of [id], one `Moved` of [body]. */
    private fun moved(id: String, body: String) = StateEventRecord(
        ref = type.ref("tenant", id),
        version = 1,
        commandId = "c-$id",
        requestId = "r-$id",
        commandType = "${type.context}.${type.name}.Move",
        commitTime = 1,
        events = listOf(StateEventPayload("${type.context}.${type.name}.Moved", 1, WowJson.mapper.readTree(body))),
        appendId = "append-$id",
    )

    @Test
    fun `the access attributes are mapped by their kinds, so a policy comparing one no stream holds is answered`():
        Unit = runBlocking {
        // #7475: an index no stream of which holds a value of them, which dynamic mapping leaves unmapped.
        createIndex()
        val queries = ElasticsearchEventQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)
        val schema = schema(queries)
        val fields = fields()
        fields.getValue("access.department").kind.assert().isEqualTo(Property.Kind.Keyword)
        fields.getValue("access.department").ignoreAbove.assert().isNull()
        fields.getValue("access.sharedWith").kind.assert().isEqualTo(Property.Kind.Keyword)
        fields.getValue("access.pages").kind.assert().isEqualTo(Property.Kind.Long)
        fields.getValue("access.published").kind.assert().isEqualTo(Property.Kind.Boolean)
        // The built-in owner and space, which the default rule compares, as strings.
        fields.getValue("access.owner").kind.assert().isEqualTo(Property.Kind.Keyword)
        fields.getValue("access.space").kind.assert().isEqualTo(Property.Kind.Keyword)
        val sharedWith = AccessAttribute.multiple<Any, String>("sharedWith", String::class.java)
        val policy = AccessPredicate.AnyOf(
            listOf(
                AccessPredicate.Comparison(AccessAttribute.SPACE, AccessOperator.EQUAL, listOf("s1")),
                AccessPredicate.Comparison(sharedWith, AccessOperator.CONTAINS, listOf("bob")),
            ),
        )
        val filter = AccessFilters.compile(policy) { QueryField("${EventStreamFields.ACCESS}.${it.name}") }
        queries.binding(type).backend.list(QueryAdmission.Trusted.list(ListQuery(filter), schema)).toList()
            .assert().isEmpty()
    }

    @Test
    fun `under validate nothing is mapped, and a load warns once of the access attributes the index lacks`():
        Unit = runBlocking {
        createIndex()
        val validating =
            ElasticsearchEventQueries(ElasticsearchFixture.client, ElasticsearchFixture.names, Ddl.VALIDATE)
        val warnings = ElasticsearchFixture.warningsOf(index) {
            schema(validating)
            // Loaded again, as another Catalog of the process loads it: the index is warned of once.
            schema(validating)
        }
        fields().keys.none { it.startsWith("events.body.") || it.startsWith("access.") }.assert().isTrue()
        warnings.size.assert().isEqualTo(1)
        warnings.single().assert().contains(
            "access.department",
            "access.sharedWith",
            "access.pages",
            "access.published",
            "access.owner",
            "access.space",
            "every events query",
        )
    }

    @Test
    fun `before the Sink's first write the queries answer nothing`(): Unit = runBlocking {
        val queries = checkNotNull(ElasticsearchFixture.store().facet<StoreQueries>())
            .events(StoreQueryOptions.DEFAULT) as ElasticsearchEventQueries
        val schema = schema(queries)
        val backend = queries.binding(type).backend
        backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema)).toList().assert().isEmpty()
        backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), schema)).count.assert()
            .isEqualTo(0L)
    }

    @Test
    fun `a Sink under validate requires its index`() {
        val store = ElasticsearchStoreProvider().open(ElasticsearchFixture.config(Ddl.VALIDATE))
        val sink = ElasticsearchEventSinks.of(store).sinkOf(type.context, type.name)
        assertThrownBy<IllegalStateException> { runBlocking { sink.prepare() } }
            .hasMessageContaining(index)
    }
}
