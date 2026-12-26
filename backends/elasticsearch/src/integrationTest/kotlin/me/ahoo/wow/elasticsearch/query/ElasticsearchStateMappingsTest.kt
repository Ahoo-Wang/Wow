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
import co.elastic.clients.elasticsearch.indices.PutMappingRequest
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.DateDiffUnit
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import java.io.StringReader

/** How each logical value of a state schema maps, and how lists stream past one page. */
class ElasticsearchStateMappingsTest {
    private val type = AggregateType(ElasticsearchFixture.newContext(), "thing")
    private val index = ElasticsearchFixture.names.snapshots(type.context, type.name)
    private val store get() = ElasticsearchFixture.store().snapshots(type.context) as ElasticsearchSnapshotStore

    private suspend fun schema(queries: ElasticsearchSnapshotQueries, declaration: QuerySchemaDeclaration): QueryModelSchema {
        val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
        return DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration)))),
            queries.binding(type).storage,
        ).schema()
    }

    private val declaration = querySchema {
        field("state.name") { types(QueryValueType.STRING) }
        field("state.day") {
            types(QueryValueType.STRING)
            semantic(Temporal.Date)
        }
        field("state.active") { types(QueryValueType.BOOLEAN) }
        field("state.score") { types(QueryValueType.INTEGER, QueryValueType.DECIMAL) }
        field("state.either") { types(QueryValueType.STRING, QueryValueType.INTEGER) }
        field("state.labels") { values { types(QueryValueType.STRING) } }
        field("state.codes") { items { types(QueryValueType.INTEGER) } }
        field("state.matrix") { items { items { types(QueryValueType.INTEGER) } } }
        field("state.address") {
            kind(QueryValueKind.OBJECT)
            property("city") { types(QueryValueType.STRING) }
            property("geo") {
                kind(QueryValueKind.OBJECT)
                property("lat") { types(QueryValueType.DECIMAL) }
            }
        }
        field("state.parts") {
            items {
                kind(QueryValueKind.OBJECT)
                property("code") { types(QueryValueType.STRING) }
            }
        }
        field("state.flat") {
            kind(QueryValueKind.OBJECT)
            property("inner") { types(QueryValueType.STRING) }
        }
    }

    private fun snapshot(id: String, state: String) = SnapshotRecord.of(
        ref = type.ref("tenant", id),
        version = 1,
        schemaFingerprint = "it",
        state = state,
        firstEventTime = 1,
        lastEventTime = 1,
    )

    @Test
    fun `each logical value maps to its kind, and a field mapped otherwise is kept`(): Unit = runBlocking {
        store.createIndex(type.name)
        // Mapped before as a nested field and a keyword: kept as they are and reported.
        ElasticsearchFixture.client.indices().putMapping(
            PutMappingRequest.of {
                it.index(index).withJson(
                    StringReader(
                        """{"properties":{"state":{"properties":{"flat":{"type":"nested"},"active":{"type":"keyword"},""" +
                            """"address":{"properties":{"geo":{"properties":{"lat":{"type":"double"}}}}}}}}}""",
                    ),
                )
            },
        ).get()
        val queries = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)
        val none = ElasticsearchSnapshotQueries(
            ElasticsearchFixture.client,
            ElasticsearchFixture.names,
            me.ahoo.wow.spi.Ddl.NONE,
        )
        val report = queries.indexes.manage(type, schema(none, declaration).let { QueryIndexPlan.of(it, emptyList()) })
        report.invalid.assert().containsExactlyInAnyOrder("state.flat", "state.active")
        report.created.assert().contains("state.name", "state.day", "state.score", "state.labels", "state.codes", "state.matrix", "state.address.city", "state.parts", "state.parts.code", "state.flat.inner")
        report.created.assert().doesNotContain("state.either", "state.address.geo.lat")
        val mapping = ElasticsearchIndexMappingResolver(ElasticsearchFixture.client).refresh(index)
        mapping.fields.getValue("state.day").kind.assert().isEqualTo(Property.Kind.Date)
        mapping.fields.getValue("state.score").kind.assert().isEqualTo(Property.Kind.Double)
        mapping.fields.getValue("state.labels").kind.assert().isEqualTo(Property.Kind.Flattened)
        mapping.fields.getValue("state.codes").kind.assert().isEqualTo(Property.Kind.Long)
        mapping.fields.getValue("state.matrix").kind.assert().isEqualTo(Property.Kind.Long)
        mapping.fields.getValue("state.parts").kind.assert().isEqualTo(Property.Kind.Nested)
        mapping.fields.getValue("state.flat.inner").kind.assert().isEqualTo(Property.Kind.Keyword)
        mapping.fields.containsKey("state.either").assert().isFalse()
        // Validate reports, without creating, what a new schema lacks.
        val validating = ElasticsearchSnapshotQueries(
            ElasticsearchFixture.client,
            ElasticsearchFixture.names,
            me.ahoo.wow.spi.Ddl.VALIDATE,
        )
        val wider = querySchema {
            field("state.name") { types(QueryValueType.STRING) }
            field("state.extra") { types(QueryValueType.BOOLEAN) }
        }
        validating.indexes.manage(type, QueryIndexPlan.of(schema(validating, wider), emptyList())).missing
            .assert().containsExactly("state.extra")
    }

    @Test
    fun `a value that became an object is reported and left alone, and a new field is mapped beside it`(): Unit =
        runBlocking {
            store.createIndex(type.name)
            // Mapped before as values, by the state of an earlier release (#10644).
            putStateMapping(
                """{"address":{"type":"keyword"},"amount":{"type":"long"},"labels":{"type":"flattened"},""" +
                    """"lines":{"type":"keyword"}}""",
            )
            val objects = querySchema {
                listOf("state.address", "state.amount", "state.labels").forEach { path ->
                    field(path) {
                        kind(QueryValueKind.OBJECT)
                        property("inner") { types(QueryValueType.STRING) }
                        property("deep") {
                            kind(QueryValueKind.OBJECT)
                            property("leaf") { types(QueryValueType.INTEGER) }
                        }
                    }
                }
                field("state.lines") {
                    items {
                        kind(QueryValueKind.OBJECT)
                        property("sku") { types(QueryValueType.STRING) }
                    }
                }
                field("state.fresh") { types(QueryValueType.STRING) }
            }
            val report = manage(objects)
            report.invalid.assert()
                .containsExactlyInAnyOrder("state.address", "state.amount", "state.labels", "state.lines")
            report.created.assert().containsExactly("state.fresh")
            val fields = ElasticsearchIndexMappingResolver(ElasticsearchFixture.client).refresh(index).fields
            fields.filterKeys { it.startsWith("state.") }.mapValues { it.value.kind }.assert().isEqualTo(
                mapOf(
                    "state.address" to Property.Kind.Keyword,
                    "state.amount" to Property.Kind.Long,
                    "state.labels" to Property.Kind.Flattened,
                    "state.lines" to Property.Kind.Keyword,
                    "state.fresh" to Property.Kind.Keyword,
                ),
            )
            // The new field answers; the objects, and what is below them, bind nothing the index could answer wrongly.
            store.save(snapshot("o1", """{"fresh":"yes"}""")).written.assert().isTrue()
            store.save(snapshot("o2", """{"fresh":"no"}""")).written.assert().isTrue()
            val queries = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)
            val bound = schema(queries, objects)
            queries.binding(type).backend
                .list(QueryAdmission.Trusted.list(ListQuery(EqualFilter(QueryField("state.fresh"), "yes")), bound))
                .toList().map { it.path("aggregateId").stringValue() }.assert().containsExactly("o1")
            listOf("state.address.inner", "state.amount.inner", "state.amount.deep.leaf").forEach { path ->
                checkNotNull(bound.field(QueryField(path))).binding(QueryCapability.EXACT_MATCH)
                    .assert().describedAs(path).isNull()
            }
        }

    @Test
    fun `an object that became a list of objects, or the other way round, is reported and gains its new fields`(): Unit =
        runBlocking {
            store.createIndex(type.name)
            putStateMapping(
                """{"single":{"properties":{"old":{"type":"keyword"}}},""" +
                    """"many":{"type":"nested","properties":{"old":{"type":"keyword"}}}}""",
            )
            val turned = querySchema {
                field("state.single") {
                    items {
                        kind(QueryValueKind.OBJECT)
                        property("old") { types(QueryValueType.STRING) }
                        property("added") { types(QueryValueType.STRING) }
                    }
                }
                field("state.many") {
                    kind(QueryValueKind.OBJECT)
                    property("old") { types(QueryValueType.STRING) }
                    property("added") { types(QueryValueType.STRING) }
                }
            }
            val report = manage(turned)
            report.invalid.assert().containsExactlyInAnyOrder("state.single", "state.many")
            report.created.assert().containsExactlyInAnyOrder("state.single.added", "state.many.added")
            val fields = ElasticsearchIndexMappingResolver(ElasticsearchFixture.client).refresh(index).fields
            fields.getValue("state.single").kind.assert().isEqualTo(Property.Kind.Object)
            fields.getValue("state.many").kind.assert().isEqualTo(Property.Kind.Nested)
        }

    /** Maps [properties] in the index's `state`, as an earlier release did. */
    private fun putStateMapping(properties: String) {
        ElasticsearchFixture.client.indices().putMapping(
            PutMappingRequest.of {
                it.index(index).withJson(StringReader("""{"properties":{"state":{"properties":$properties}}}"""))
            },
        ).get()
    }

    /** What a node maps of [declaration] at its start, under `auto`. */
    private suspend fun manage(declaration: QuerySchemaDeclaration): QueryIndexReport {
        val none = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names, Ddl.NONE)
        return ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)
            .indexes.manage(type, QueryIndexPlan.of(schema(none, declaration), emptyList()))
    }

    @Test
    @Suppress("LongMethod") // One schema of every kind of string, then each field's mapping checked: a list, not steps.
    fun `a string is a keyword, with a text field only where its schema marks it as prose`(): Unit = runBlocking {
        store.createIndex(type.name)
        // Mapped before: a keyword without the text field, one whose text field is a keyword, one with a text field.
        ElasticsearchFixture.client.indices().putMapping(
            PutMappingRequest.of {
                it.index(index).withJson(
                    StringReader(
                        """{"properties":{"state":{"properties":{"later":{"type":"keyword","ignore_above":100},""" +
                            """"bare":{"type":"keyword"},""" +
                            """"odd":{"type":"keyword","fields":{"text":{"type":"keyword"}}},""" +
                            """"unmarked":{"type":"keyword","fields":{"text":{"type":"text"}}}}}}}""",
                    ),
                )
            },
        ).get()
        val prose = querySchema {
            field("state.title") {
                types(QueryValueType.STRING)
                text()
            }
            field("state.code") { types(QueryValueType.STRING) }
            field("state.tags") {
                items {
                    types(QueryValueType.STRING)
                    text()
                }
            }
            field("state.later") {
                types(QueryValueType.STRING)
                text()
            }
            field("state.bare") {
                types(QueryValueType.STRING)
                text()
            }
            field("state.odd") {
                types(QueryValueType.STRING)
                text()
            }
            field("state.unmarked") { types(QueryValueType.STRING) }
        }
        val queries = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)
        val none = ElasticsearchSnapshotQueries(
            ElasticsearchFixture.client,
            ElasticsearchFixture.names,
            me.ahoo.wow.spi.Ddl.NONE,
        )
        val planned = schema(none, prose)
        val report = queries.indexes.manage(type, QueryIndexPlan.of(planned, emptyList()))
        report.created.assert().contains(
            "state.title",
            "state.code",
            "state.tags",
            "state.later.text",
            "state.bare.text"
        )
        report.invalid.assert().containsExactly("state.odd.text")
        val mapping = ElasticsearchIndexMappingResolver(ElasticsearchFixture.client).refresh(index)
        mapping.fields.getValue("state.title").multiFields.assert().containsExactly("state.title.text")
        mapping.fields.getValue("state.title.text").kind.assert().isEqualTo(Property.Kind.Text)
        mapping.fields.getValue("state.tags").multiFields.assert().containsExactly("state.tags.text")
        mapping.fields.getValue("state.code").multiFields.assert().isEmpty()
        // The keyword mapped before keeps its cap and gains the text field; a removed marker leaves its field.
        mapping.fields.getValue("state.later").ignoreAbove.assert().isEqualTo(100)
        mapping.fields.getValue("state.later.text").kind.assert().isEqualTo(Property.Kind.Text)
        mapping.fields.getValue("state.bare").ignoreAbove.assert().isNull()
        mapping.fields.getValue("state.bare.text").kind.assert().isEqualTo(Property.Kind.Text)
        mapping.fields.getValue("state.unmarked.text").kind.assert().isEqualTo(Property.Kind.Text)
        // What the schema grants: search on the marked strings the index maps a text field for, and nothing else.
        val bound = schema(queries, prose)
        checkNotNull(
            bound.field(QueryField("state.title"))
        ).binding(QueryCapability.FULL_TEXT_TERMS)!!.physicalField.path
            .assert().isEqualTo("state.title.text")
        checkNotNull(
            bound.field(QueryField("state.later"))
        ).binding(QueryCapability.FULL_TEXT_TERMS)!!.physicalField.path
            .assert().isEqualTo("state.later.text")
        listOf("state.code", "state.odd", "state.unmarked").forEach { path ->
            checkNotNull(bound.field(QueryField(path))).binding(QueryCapability.FULL_TEXT_TERMS).assert().isNull()
        }
    }

    @Test
    fun `the documents written before a field is mapped are indexed again by a throttled task`(): Unit = runBlocking {
        ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names).indexes.prepare(type)
        for (n in 1..3) {
            store.save(snapshot("r$n", """{"name":"N$n"}"""))
        }
        // At the store's rate, and with no limit at -1.
        mapOf(50 to 50.0, -1 to -1.0).forEach { (rate, reported) ->
            // A rewrite reads the index as last refreshed: one just ended would leave every document a version conflict.
            ElasticsearchFixture.client.indices().refresh { it.index(index) }.get()
            val mappings = ElasticsearchStateMappings(
                ElasticsearchFixture.client,
                ElasticsearchIndexMappingResolver(ElasticsearchFixture.client),
                ElasticsearchPayload.Root(SnapshotFields.STATE),
                rewriteRate = rate,
            )
            val task = mappings.rewrite(index, listOf("state.name"))
            val done = ElasticsearchFixture.client.tasks().get { it.taskId(task).waitForCompletion(true) }.get()
            done.completed().assert().isTrue()
            val response = checkNotNull(done.response()).toJson().asJsonObject()
            response.getJsonNumber("requests_per_second").doubleValue().assert().isEqualTo(reported)
            response.getInt("updated").assert().isEqualTo(3)
        }
    }

    @Test
    fun `a list streams page after page past its batch`(): Unit = runBlocking {
        val queries = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)
        queries.indexes.prepare(type)
        for (n in 1..5) {
            store.save(snapshot("t$n", """{"name":"N$n"}"""))
        }
        val schema = schema(queries, declaration)
        val backend = ElasticsearchQueryBackend(
            QueryModelRef.Snapshot(type),
            ElasticsearchFixture.client,
            index,
            SnapshotDocumentsForTest,
            batchSize = 2,
        )
        val sort = listOf(Sort(QueryField("aggregateId"), Sort.Direction.ASC))
        backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter, sort = sort), schema)).toList()
            .map { it.path("aggregateId").stringValue() }.assert().containsExactly("t1", "t2", "t3", "t4", "t5")
        backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter, sort = sort, limit = 3), schema)).toList()
            .map { it.path("aggregateId").stringValue() }.assert().containsExactly("t1", "t2", "t3")
        backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter, sort = sort, limit = 4), schema)).toList()
            .size.assert().isEqualTo(4)
    }

    @Test
    fun `date and epoch-second fields group by calendar units and parts`(): Unit = runBlocking {
        val queries = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)
        queries.indexes.prepare(type)
        val dates = querySchema {
            field("state.day") {
                types(QueryValueType.STRING)
                semantic(Temporal.Date)
            }
            field("state.at") {
                types(QueryValueType.INTEGER)
                temporalEpoch(java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        val schema = schema(queries, dates)
        store.save(snapshot("d1", """{"day":"2024-01-01T10:00:00Z","at":1704103200}"""))
        store.save(snapshot("d2", """{"day":"2024-01-02T11:00:00Z","at":1704193200}"""))
        val reloaded = schema(queries, dates)
        val backend = queries.binding(type).backend
        suspend fun groups(group: AggregationGroup, vararg metrics: AggregationMetric) = backend.aggregate(
            QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    groupBy = listOf(group),
                    metrics = metrics.toList().ifEmpty { listOf(AggregationMetric.Count("count")) },
                ),
                reloaded,
            ),
        ).toList()
        groups(AggregationGroup.DateHistogram(QueryField("state.day"), "day", AggregationDateUnit.DAY)).size
            .assert().isEqualTo(2)
        groups(AggregationGroup.DateHistogram(QueryField("state.day"), "second", AggregationDateUnit.SECOND)).size
            .assert().isEqualTo(2)
        groups(AggregationGroup.DateHistogram(QueryField("state.at"), "month", AggregationDateUnit.MONTH)).single()
            .path("count").longValue().assert().isEqualTo(2L)
        groups(AggregationGroup.DatePart(QueryField("state.at"), "hour", AggregationDatePart.HOUR_OF_DAY)).size
            .assert().isEqualTo(2)
        groups(AggregationGroup.DatePart(QueryField("state.day"), "weekday", AggregationDatePart.DAY_OF_WEEK)).size
            .assert().isEqualTo(2)
        groups(
            AggregationGroup.Terms(QueryField("state.day"), "key"),
            AggregationMetric.Numeric(
                AggregationFunction.MAX,
                AggregationExpression.DateDiff(QueryField("state.day"), QueryField("state.at"), DateDiffUnit.HOUR),
                "lag",
            ),
            AggregationMetric.Last(QueryField("state.day"), "last", QueryField("state.at")),
        ).map { it.path("lag").doubleValue() }.assert().containsExactly(0.0, 0.0)
        schema.provisional.assert().isFalse()
    }

    private object SnapshotDocumentsForTest : ElasticsearchQueryDocuments {
        override val payload: String = "state"
        override fun record(source: tools.jackson.databind.node.ObjectNode) =
            me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.record(source)
    }
}
