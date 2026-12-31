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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.tck.QueryBackendSpec
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.tck.ExactJson
import org.junit.jupiter.api.Test
import java.io.StringReader

/** How the snapshot queries manage an index: its creation, its state mapping under each DDL mode, a missing index. */
class ElasticsearchSnapshotQueriesTest {
    private val type = AggregateType(ElasticsearchFixture.newContext(), "order")
    private val index = ElasticsearchFixture.names.snapshots(type.context, type.name)

    private fun queries(ddl: Ddl = Ddl.AUTO) =
        ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names, ddl)

    private suspend fun schema(
        queries: ElasticsearchSnapshotQueries,
        declaration: QuerySchemaDeclaration = QueryBackendSpec.DECLARATION,
    ): QueryModelSchema {
        val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
        return DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration)))),
            queries.binding(type).storage,
        ).schema()
    }

    private fun snapshot(id: String, state: String) = SnapshotRecord.of(
        ref = type.ref("tenant", id),
        version = 1,
        schemaFingerprint = "it",
        state = state,
        firstEventTime = 1,
        lastEventTime = 1,
        appendId = "append-1",
    )

    private val store get() = ElasticsearchFixture.store().snapshots(type.context) as ElasticsearchSnapshotStore

    @Test
    fun `a query of an index deleted under its table's record is refused by name, never answered as empty`(): Unit =
        runBlocking {
            val queries =
                ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names, store = "es")
            // The claim makes the index, then records its table.
            store.prepare(type)
            store.replace(type, null, SnapshotTable(1, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
            val backend = queries.binding(type).backend
            val schema = schema(queries)
            val counted = QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), schema)
            backend.countBounded(counted).count.assert().isEqualTo(0L)
            ElasticsearchFixture.client.indices().delete { it.index(ElasticsearchIndices.concreteOf(index)) }.await()
            val refused = runCatching { backend.countBounded(counted) }.exceptionOrNull()
            refused.assert().isInstanceOf(QueryDatasetUnavailableException::class.java)
            refused!!.message.assert().contains("[$type]").contains("removed from their store")
                .doesNotContain("generation")
            runCatching { backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema)).toList() }
                .exceptionOrNull().assert().isInstanceOf(QueryDatasetUnavailableException::class.java)
            // A schema read since is the provisional one of a missing index: its query is refused alike.
            val since =
                ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names, store = "es")
            val provisional = schema(since)
            provisional.provisional.assert().isTrue()
            val again = QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), provisional)
            runCatching { since.binding(type).backend.countBounded(again) }.exceptionOrNull()
                .assert().isInstanceOf(QueryDatasetUnavailableException::class.java)
        }

    @Test
    fun `a missing index of a store with no table registry yet is empty, removed under no record`(): Unit = runBlocking {
        // Under a prefix nothing was written with: neither the index nor the registry of the tables exists.
        val names = ElasticsearchNames("q" + System.nanoTime().toString(RADIX))
        val fresh = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, names)
        val counted = QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), schema(fresh))
        fresh.binding(type).backend.countBounded(counted).count.assert().isEqualTo(0L)
    }

    @Test
    fun `a missing index answers nothing against the schema it will be created with`(): Unit = runBlocking {
        val queries = queries()
        val schema = schema(queries)
        schema.provisional.assert().isTrue()
        val backend = queries.binding(type).backend
        backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema)).toList().assert().isEmpty()
        backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), schema)).count
            .assert().isEqualTo(0L)
        backend.paged(QueryAdmission.Trusted.paged(PagedQuery(MatchAllFilter), schema)).total.assert().isEqualTo(0L)
        backend.paged(QueryAdmission.Trusted.paged(PagedQuery(MatchAllFilter, total = TotalMode.NONE), schema))
            .list.assert().isEmpty()
        backend.cursor(QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter), schema)).list.assert().isEmpty()
        backend.aggregate(
            QueryAdmission.Trusted.aggregate(
                AggregationQuery(metrics = listOf(AggregationMetric.Count("count"))),
                schema
            ),
        ).toList().single().path("count").longValue().assert().isEqualTo(0L)
        // Created since: a query admitted against the provisional schema is refused.
        store.prepare(type)
        runCatching { backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema)).toList() }
            .exceptionOrNull().assert().isInstanceOf(QuerySchemaUnavailableException::class.java)
        runCatching { backend.paged(QueryAdmission.Trusted.paged(PagedQuery(MatchAllFilter), schema)) }
            .exceptionOrNull().assert().isInstanceOf(QuerySchemaUnavailableException::class.java)
        schema(queries).provisional.assert().isFalse()
    }

    @Test
    fun `a failure other than a missing index fails the query and the load`(): Unit = runBlocking {
        val queries = queries()
        queries.indexes.prepare(type)
        store.save(snapshot("a", """{"name":"A"}"""))
        val schema = schema(queries)
        ElasticsearchFixture.client.indices().close { it.index(index) }.get()
        val backend = queries.binding(type).backend
        runCatching { backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema)).toList() }
            .exceptionOrNull().assert().isNotNull()
        runCatching { backend.paged(QueryAdmission.Trusted.paged(PagedQuery(MatchAllFilter), schema)) }
            .exceptionOrNull().assert().isNotNull()
        runCatching { store.load(type.ref("tenant", "a")) }.exceptionOrNull().assert().isNotNull()
        ElasticsearchFixture.client.indices().open { it.index(index) }.get()
    }

    @Test
    fun `startup prepares the index and maps the state, and a later field reindexes the documents`(): Unit = runBlocking {
        val queries = queries()
        queries.indexes.prepare(type)
        // A snapshot written before its state was mapped: indexed again once the mapping comes.
        store.save(
            snapshot("early", """{"name":"Early","amount":1.10,"quantity":1,"big":123456789012345678901234567890}""")
        ).written.assert().isTrue()
        // A schema compiled without mapping anything (`none`), as the host compiles one before it manages the indexes.
        val report = queries.indexes.manage(type, QueryIndexPlan.of(schema(queries(Ddl.NONE)), emptyList()))
        report.created.assert().contains("state.name", "state.lines", "state.lines.sku")
        // What it mapped was missing, as every store reports what it built.
        report.missing.assert().containsAll(report.created)
        queries.indexes.manage(type, QueryIndexPlan.of(schema(queries), emptyList()))
            .assert().isEqualTo(QueryIndexReport.NONE)
        val schema = schema(queries)
        schema.field(QueryField("state.name"))?.binding(QueryCapability.EXACT_MATCH).assert().isNotNull()
        val backend = queries.binding(type).backend
        var found = emptyList<String>()
        repeat(REINDEX_ATTEMPTS) {
            if (found.isEmpty()) {
                ElasticsearchFixture.client.indices().refresh { it.index(index) }.get()
                found = backend.list(
                    QueryAdmission.Trusted.list(ListQuery(EqualFilter(QueryField("state.name"), "Early")), schema),
                ).toList().map { it.path("aggregateId").stringValue() }
                if (found.isEmpty()) delay(REINDEX_WAIT)
            }
        }
        found.assert().containsExactly("early")
        // Reindexing kept the state exactly as it was written.
        ExactJson.of(checkNotNull(store.load(type.ref("tenant", "early"))).state)
            .assert().isEqualTo(
                ExactJson.of("""{"name":"Early","amount":1.10,"quantity":1,"big":123456789012345678901234567890}""")
            )
    }

    @Test
    fun `validate reports the missing fields and those mapped otherwise, none touches nothing`(): Unit = runBlocking {
        store.prepare(type)
        ElasticsearchFixture.client.indices().putMapping(
            PutMappingRequest.of {
                it.index(index)
                    .withJson(StringReader("""{"properties":{"state":{"properties":{"name":{"type":"long"}}}}}"""))
            },
        ).get()
        val validating = queries(Ddl.VALIDATE)
        validating.indexes.prepare(type)
        val report = validating.indexes.manage(type, QueryIndexPlan.of(schema(validating), emptyList()))
        report.created.assert().isEmpty()
        report.missing.assert().contains("state.status")
        report.invalid.assert().containsExactly("state.name")
        val none = queries(Ddl.NONE)
        none.indexes.manage(type, QueryIndexPlan.of(schema(none), emptyList()))
            .assert().isEqualTo(QueryIndexReport.NONE)
        validating.indexes.inspect(type, QueryIndexPlan.of(schema(validating), emptyList())).assert().isEqualTo(report)
        // A field once mapped stays mapped: nothing to drop.
        validating.indexes.dropUnplanned(type, QueryIndexPlan.of(schema(validating), emptyList())).assert().isEmpty()
        none.indexes.prepare(type)
        schema(none).field(QueryField("state.status"))?.binding(QueryCapability.EXACT_MATCH).assert().isNull()
        // Auto adds what is missing and keeps the field mapped otherwise.
        queries().indexes.manage(type, QueryIndexPlan.of(schema(queries()), emptyList())).invalid
            .assert().containsExactly("state.name")
    }

    @Test
    fun `startup maps the declared access attributes by their kinds, and validate reports those the index lacks`():
        Unit = runBlocking {
        // #7475: an index no snapshot of which holds a value of them, which dynamic mapping leaves unmapped.
        store.prepare(type)
        val validating = queries(Ddl.VALIDATE)
        validating.indexes.manage(type, QueryIndexPlan.of(schema(validating, ACCESS), emptyList())).missing
            .assert().contains(*ACCESS_FIELDS)
        // Under none nothing maps them and no start check refuses them: a load warns once, naming them.
        val none = queries(Ddl.NONE)
        val warnings = ElasticsearchFixture.warningsOf(index) {
            schema(none, ACCESS)
            schema(none, ACCESS)
        }
        warnings.size.assert().isEqualTo(1)
        warnings.single().assert().contains(*ACCESS_FIELDS).contains("every snapshot query")
        val queries = queries()
        queries.indexes.manage(type, QueryIndexPlan.of(schema(queries(Ddl.NONE), ACCESS), emptyList())).created
            .assert().contains(*ACCESS_FIELDS)
        val fields = ElasticsearchIndexMappingResolver(ElasticsearchFixture.client).refresh(index).fields
        fields.getValue("access.department").kind.assert().isEqualTo(Property.Kind.Keyword)
        // None dropped as over-long, as the dynamic template maps a value, so an attribute's presence is exact.
        fields.getValue("access.department").ignoreAbove.assert().isNull()
        fields.getValue("access.sharedWith").kind.assert().isEqualTo(Property.Kind.Keyword)
        fields.getValue("access.pages").kind.assert().isEqualTo(Property.Kind.Long)
        fields.getValue("access.published").kind.assert().isEqualTo(Property.Kind.Boolean)
        queries.indexes.manage(type, QueryIndexPlan.of(schema(queries, ACCESS), emptyList()))
            .assert().isEqualTo(QueryIndexReport.NONE)
    }

    @Test
    fun `a page reaches only as far as the index's result window`(): Unit = runBlocking {
        val queries = queries()
        queries.indexes.prepare(type)
        store.save(snapshot("a", """{"name":"A"}"""))
        val schema = schema(queries)
        schema.storage.paging.maxOffsetWindow.assert().isEqualTo(DEFAULT_MAX_RESULT_WINDOW)
        queries.binding(type).backend.paged(
            QueryAdmission.Trusted.paged(PagedQuery(MatchAllFilter, pagination = Pagination(1, 1)), schema),
        ).list.size.assert().isEqualTo(1)
    }

    @Test
    @Suppress("LongMethod")
    fun `mismatched search_after value on date, boolean, or metadata field is refused as invalid cursor`(): Unit =
        runBlocking {
            val decl = querySchema {
                field("state.happenedAt") {
                    types(QueryValueType.STRING)
                    semantic(me.ahoo.wow.query.schema.Temporal.Date)
                }
                field("state.active") { types(QueryValueType.BOOLEAN) }
            }
            val queries = queries()
            queries.indexes.prepare(type)
            queries.indexes.manage(type, QueryIndexPlan.of(schema(queries(Ddl.NONE), decl), emptyList()))
            store.save(snapshot("a", """{"happenedAt":"2025-01-01T00:00:00Z","active":true}"""))
            store.save(snapshot("b", """{"happenedAt":"2025-01-02T00:00:00Z","active":false}"""))
            val schema = schema(queries, decl)
            ElasticsearchFixture.client.indices().refresh { it.index(index) }.get()
            val backend = queries.binding(type).backend

            fun replaceSlot0(token: String, mutate: (tools.jackson.databind.node.ArrayNode) -> Unit): String {
                val bytes = java.util.Base64.getUrlDecoder().decode(token)
                val header = bytes.copyOf(17)
                val arr = me.ahoo.wow.spi.json.WowJson.mapper.readTree(bytes.copyOfRange(17, bytes.size))
                    as tools.jackson.databind.node.ArrayNode
                mutate(arr)
                return java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(header + me.ahoo.wow.spi.json.WowJson.mapper.writeValueAsBytes(arr))
            }

            val byDate = listOf(
                me.ahoo.wow.api.query.Sort(QueryField("state.happenedAt"), me.ahoo.wow.api.query.Sort.Direction.ASC),
            )
            val dateFirstQuery = me.ahoo.wow.api.query.CursorQuery(MatchAllFilter, sort = byDate, size = 1)
            val dateToken = checkNotNull(
                backend.cursor(QueryAdmission.Trusted.cursor(dateFirstQuery, schema)).nextCursor,
            )
            backend.cursor(
                QueryAdmission.Trusted.cursor(
                    me.ahoo.wow.api.query.CursorQuery(MatchAllFilter, sort = byDate, size = 1, cursor = dateToken),
                    schema,
                ),
            ).list.map { it.path("aggregateId").stringValue() }.assert().containsExactly("b")

            val byBool = listOf(
                me.ahoo.wow.api.query.Sort(QueryField("state.active"), me.ahoo.wow.api.query.Sort.Direction.ASC),
            )
            val boolFirstQuery = me.ahoo.wow.api.query.CursorQuery(MatchAllFilter, sort = byBool, size = 1)
            val boolToken = checkNotNull(
                backend.cursor(QueryAdmission.Trusted.cursor(boolFirstQuery, schema)).nextCursor,
            )
            backend.cursor(
                QueryAdmission.Trusted.cursor(
                    me.ahoo.wow.api.query.CursorQuery(MatchAllFilter, sort = byBool, size = 1, cursor = boolToken),
                    schema,
                ),
            ).list.map { it.path("aggregateId").stringValue() }.assert().containsExactly("a")

            val byVersion = listOf(
                me.ahoo.wow.api.query.Sort(QueryField("version"), me.ahoo.wow.api.query.Sort.Direction.ASC),
            )
            val versionToken = checkNotNull(
                backend.cursor(
                    QueryAdmission.Trusted.cursor(
                        me.ahoo.wow.api.query.CursorQuery(MatchAllFilter, sort = byVersion, size = 1),
                        schema,
                    ),
                ).nextCursor,
            )

            listOf(
                "date-str" to (byDate to replaceSlot0(dateToken) { it.set(0, "not-a-date") }),
                "date-null" to (byDate to replaceSlot0(dateToken) { it.setNull(0) }),
                "bool-str" to (byBool to replaceSlot0(boolToken) { it.set(0, "not-a-bool") }),
                "bool-null" to (byBool to replaceSlot0(boolToken) { it.setNull(0) }),
                "version-null" to (byVersion to replaceSlot0(versionToken) { it.setNull(0) }),
            ).forEach { (label, pair) ->
                val (sort, bad) = pair
                val error = runCatching {
                    backend.cursor(
                        QueryAdmission.Trusted.cursor(
                            me.ahoo.wow.api.query.CursorQuery(MatchAllFilter, sort = sort, size = 1, cursor = bad),
                            schema,
                        ),
                    )
                }.exceptionOrNull()
                (error as? me.ahoo.wow.query.error.QueryRequestException)?.violation.assert()
                    .describedAs("mismatched $label (error=$error)")
                    .isEqualTo(me.ahoo.wow.query.schema.QueryViolation.InvalidCursor)
            }
        }

    private companion object {
        const val REINDEX_ATTEMPTS = 50
        const val REINDEX_WAIT = 100L
        const val RADIX = 36

        /** An access attribute of each kind, a multiple one among them, as the Manifest types them. */
        val ACCESS: QuerySchemaDeclaration = querySchema {
            field("access.department") { types(QueryValueType.STRING) }
            field("access.sharedWith") { items { types(QueryValueType.STRING) } }
            field("access.pages") { types(QueryValueType.INTEGER) }
            field("access.published") { types(QueryValueType.BOOLEAN) }
        }
        val ACCESS_FIELDS = arrayOf("access.department", "access.sharedWith", "access.pages", "access.published")
    }
}
