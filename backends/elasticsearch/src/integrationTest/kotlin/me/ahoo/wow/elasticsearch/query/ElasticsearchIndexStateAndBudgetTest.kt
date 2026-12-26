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

import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.mapping.Property
import co.elastic.clients.elasticsearch.indices.PutMappingRequest
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventSinks
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.StringReader

/**
 * What an index is left with once its fields are mapped, against a real cluster: a field it maps otherwise than
 * declared stays reported on every node (#10756), and fields beyond its `index.mapping.total_fields.limit`, counted as
 * Elasticsearch counts them, are refused with a remedy that works as written, nothing mapped (#10757).
 */
class ElasticsearchIndexStateAndBudgetTest {
    private val type = AggregateType(ElasticsearchFixture.newContext(), "order")
    private val snapshots = ElasticsearchFixture.names.snapshots(type.context, type.name)
    private val events = ElasticsearchFixture.names.events(type.context, type.name)
    private val store get() = ElasticsearchFixture.store().snapshots(type.context) as ElasticsearchSnapshotStore

    /** The snapshot queries of a node of its own. */
    private fun node(ddl: Ddl = Ddl.AUTO) =
        ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names, ddl)

    private suspend fun schema(
        queries: ElasticsearchSnapshotQueries,
        declaration: QuerySchemaDeclaration,
    ): QueryModelSchema {
        val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
        return DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration)))),
            queries.binding(type).storage,
        ).schema()
    }

    /** The plan of [declaration], compiled where nothing is mapped, as the host compiles one before it manages it. */
    private suspend fun plan(declaration: QuerySchemaDeclaration): QueryIndexPlan =
        QueryIndexPlan.of(schema(node(Ddl.NONE), declaration), emptyList())

    /** The mapping of [index] now. */
    private suspend fun mapping(index: String): ElasticsearchIndexMapping =
        ElasticsearchIndexMappingResolver(ElasticsearchFixture.client).refresh(index)

    /** Maps [properties] on [index], as an operator does. */
    private suspend fun put(index: String, properties: String) {
        ElasticsearchFixture.client.indices().putMapping(
            PutMappingRequest.of { it.index(index).withJson(StringReader("""{"properties":$properties}""")) },
        ).awaitElasticsearch()
    }

    private suspend fun settings(index: String, body: String) {
        ElasticsearchFixture.client.indices().putSettings { it.index(index).withJson(StringReader(body)) }
            .awaitElasticsearch()
    }

    private suspend fun limit(index: String, fields: Int) =
        settings(index, """{"${ElasticsearchFieldBudget.SETTING}": $fields}""")

    @Test
    fun `a field mapped otherwise stays reported on every node once the missing ones are mapped (#10756)`(): Unit =
        runBlocking {
            store.createIndex(type.name)
            put(snapshots, """{"state":{"properties":{"a":{"type":"keyword"}}}}""")
            val plan = plan(MISMATCHED)
            val nodes = listOf(node(), node())

            val report = nodes.first().indexes.manage(type, plan)
            report.created.assert().contains("state.b").doesNotContain("state.a")
            report.invalid.assert().containsExactly("state.a")

            nodes.forEach { node ->
                repeat(2) {
                    val found = node.indexes.inspect(type, plan)
                    found.missing.assert().isEmpty()
                    found.invalid.assert().containsExactly("state.a")
                }
                node.indexes.manage(type, plan).invalid.assert().containsExactly("state.a")
                // The other field is queried as declared.
                schema(node, MISMATCHED).field(QueryField("state.b"))?.binding(QueryCapability.EXACT_MATCH)
                    .assert().isNotNull()
            }
            mapping(snapshots).fields.getValue("state.a").kind.assert().isEqualTo(Property.Kind.Keyword)
        }

    @Test
    fun `fields that fit the limit exactly are mapped, and one field less of room refuses them all (#10757)`(): Unit =
        runBlocking {
            store.createIndex(type.name)
            val plan = plan(WIDE)
            val before = mapping(snapshots)
            before.fieldLimit.assert().isEqualTo(DEFAULT_TOTAL_FIELDS_LIMIT)
            val state = ElasticsearchPayload.Root(SnapshotFields.STATE)
            val access = ElasticsearchPayload.Access(SnapshotFields.ACCESS)
            val budget = ElasticsearchIndexStatePlanner.plan(plan.logical, before, listOf(state, access)).budget
            budget.reserved.assert().isGreaterThan(0)

            limit(snapshots, budget.total - 1)
            // A start fails with the operator remedy; each query fails with a client-safe wrapper over it.
            assertThrows<IllegalStateException> { node().indexes.manage(type, plan) }.message.assert()
                .contains("[$snapshots]", "${budget.total} in all", "is ${budget.total - 1}")
            val queryFailure = assertThrows<QuerySchemaUnavailableException> { schema(node(), WIDE) }
            queryFailure.message.assert()
                .doesNotContain("PUT /")
                .doesNotContain(ElasticsearchFieldBudget.SETTING)
            queryFailure.cause?.message.assert().contains(ElasticsearchFieldBudget.SETTING)
            val refused = mapping(snapshots)
            refused.fields.keys.assert().isEqualTo(before.fields.keys)
            refused.owedRewrites.assert().isEmpty()

            limit(snapshots, budget.total)
            node().indexes.manage(type, plan).created.assert()
                .contains("state.name", "state.lines", "state.lines.sku", "state.address.city", "access.region")

            // The room left is the access markers' alone: they fit, and then Elasticsearch takes no field more.
            val attributes = checkNotNull(plan.logical.root.properties[SnapshotFields.ACCESS]).properties.keys
            val markers = attributes.joinToString { """"$it":{"type":"boolean"}""" }
            put(snapshots, """{"access_present":{"properties":{$markers}}}""")
            val full = mapping(snapshots)
            full.fieldCount.assert().isEqualTo(budget.total)
            val failure = assertThrows<ElasticsearchException> {
                put(snapshots, """{"state":{"properties":{"more":{"type":"long"}}}}""")
            }
            ElasticsearchFailures.isFieldLimit(failure).assert().isTrue()
            limit(snapshots, full.fieldCount + 1)
            put(snapshots, """{"state":{"properties":{"more":{"type":"long"}}}}""")
            mapping(snapshots).fieldCount.assert().isEqualTo(full.fieldCount + 1)
        }

    @Test
    fun `events of a thousand fields are refused until the limit is raised as the refusal says (#10757)`(): Unit =
        runBlocking {
            ElasticsearchEventSinks.of(ElasticsearchFixture.store()).sinkOf(type.context, type.name).prepare()
            val before = mapping(events)
            val queries = ElasticsearchEventQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)
            val manifest = wideEvents()
            suspend fun load(): QueryModelSchema = QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
                .compile(QuerySchemaContext(QueryModelRef.Events(type)), queries.binding(type).storage)
                .schema()

            val queryFailure = assertThrows<QuerySchemaUnavailableException> { load() }
            queryFailure.message.assert()
                .doesNotContain("PUT /")
                .doesNotContain(ElasticsearchFieldBudget.SETTING)
            val refusal = checkNotNull(queryFailure.cause?.message)
            refusal.assert().contains("[$events]", ElasticsearchFieldBudget.SETTING, "is $DEFAULT_TOTAL_FIELDS_LIMIT")
            val refused = mapping(events)
            refused.fields.keys.assert().isEqualTo(before.fields.keys)
            refused.owedRewrites.assert().isEmpty()

            // The remedy as it is written, and the same node, not started again.
            val (index, body) = checkNotNull(REMEDY.find(refusal)).destructured
            settings(index, body)
            load()
            val mapped = mapping(events).fields.filterKeys { it.startsWith("events.body.") }
            mapped.size.assert().isEqualTo(EVENTS * FIELDS)
            mapped.values.all { it.kind == Property.Kind.Long }.assert().isTrue()
        }

    /** One type whose [EVENTS] events declare [FIELDS] integers each, none of them alike. */
    private fun wideEvents(): Manifest {
        val names = (0 until EVENTS).map { "e$it" }
        return Manifest(
            contexts = listOf(
                ContextManifest(
                    type.context,
                    aggregates = listOf(
                        AggregateManifest(
                            type.name,
                            state = StateManifest("#/\$defs/t.State"),
                            events = names.map { EventManifest(it, schema = "#/\$defs/t.$it") },
                        ),
                    ),
                ),
            ),
            defs = mapOf("t.State" to mapOf("type" to "object")) + names.associate { name ->
                "t.$name" to mapOf(
                    "type" to "object",
                    "properties" to (0 until FIELDS).associate {
                        "${name}_f$it" to mapOf("type" to "integer", "format" to "int32")
                    },
                )
            },
        )
    }

    private companion object {
        const val EVENTS = 10
        const val FIELDS = 100

        /** The request a refusal asks for: its index and its body. */
        val REMEDY = Regex("""PUT /(\S+)/_settings (\{[^}]*})""")

        val MISMATCHED: QuerySchemaDeclaration = querySchema {
            field("state.a") { types(QueryValueType.INTEGER) }
            field("state.b") { types(QueryValueType.STRING) }
        }

        /** An object, a nested list and prose, each of which holds fields and is one, and an access attribute. */
        val WIDE: QuerySchemaDeclaration = querySchema {
            field("state.name") {
                types(QueryValueType.STRING)
                text()
            }
            field("state.lines") {
                items {
                    kind(QueryValueKind.OBJECT)
                    property("sku") { types(QueryValueType.STRING) }
                }
            }
            field("state.address") {
                kind(QueryValueKind.OBJECT)
                property("city") { types(QueryValueType.STRING) }
            }
            field("access.region") { types(QueryValueType.STRING) }
        }
    }
}
