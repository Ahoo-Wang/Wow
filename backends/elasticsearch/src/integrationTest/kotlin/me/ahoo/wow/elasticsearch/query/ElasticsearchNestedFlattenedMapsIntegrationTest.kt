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
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.dsl.FilterDsl
import me.ahoo.wow.api.query.dsl.filter
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventSinks
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.descriptor.DynamicFieldDescriptor
import me.ahoo.wow.query.events.EventQueryGateways
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.io.StringReader

/**
 * The maps below an array, in a real index: an event's body and the items of the state's lists, one list in another
 * included, each map a `flattened` field in the `nested` mapping of its array (#10790).
 */
class ElasticsearchNestedFlattenedMapsIntegrationTest {
    private val type = AggregateType(ElasticsearchFixture.newContext(), "order")
    private val snapshotIndex = ElasticsearchFixture.names.snapshots(type.context, type.name)
    private val eventIndex = ElasticsearchFixture.names.events(type.context, type.name)
    private val store by lazy { ElasticsearchFixture.store().snapshots(type.context) as ElasticsearchSnapshotStore }

    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                type.context,
                aggregates = listOf(
                    AggregateManifest(
                        type.name,
                        state = StateManifest(Manifest.schemaRef("State")),
                        events = listOf(EventManifest("Priced", schema = Manifest.schemaRef("Priced"))),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "State" to properties(
                "lines" to list(LINE),
                "orders" to list(properties("lines" to list(LINE))),
            ),
            "Priced" to properties("tags" to map(TEXT), "limits" to map(LONG)),
        ),
    )

    /** A model as a node queries it once it loaded its schema, which maps the fields its index lacks. */
    private class Queried(
        private val gateway: QueryGateway,
        private val backend: QueryBackend,
        private val schema: QueryModelSchema,
    ) {
        suspend fun patterns(): Map<String, DynamicFieldDescriptor> =
            gateway.describe(QueryEntry.HTTP, QueryCaller.IN_PROCESS, LIMIT).dynamic.associateBy { it.pattern }

        suspend fun records(block: FilterDsl.() -> Unit): List<ObjectNode> =
            backend.list(QueryAdmission.Trusted.list(ListQuery(filter(block), limit = LIMIT), schema)).toList()

        /** Asserts that [block] matches the records of [ids] and no other. */
        suspend fun matches(vararg ids: String, block: FilterDsl.() -> Unit) {
            records(block).map { it.path("aggregateId").stringValue() }.assert()
                .describedAs("${filter(block)}").containsExactlyInAnyOrder(*ids)
        }

        fun refuses(block: FilterDsl.() -> Unit) {
            assertThrownBy<QuerySchemaValidationException> {
                QueryAdmission.Trusted.list(ListQuery(filter(block), limit = LIMIT), schema)
            }.satisfies({
                (it as QuerySchemaValidationException).violation.assert()
                    .isInstanceOf(QueryViolation.UnsupportedCapability::class.java)
            })
        }
    }

    private suspend fun snapshots(): Queried {
        val queries = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)
        val binding = queries.binding(type)
        val provider = DefaultQueryModelSchemaProvider(
            QuerySchemaContext(QueryModelRef.Snapshot(type)),
            listOf(ManifestQuerySchemaSource(manifest)),
            binding.storage,
        )
        return Queried(
            DefaultQueryGateway(QueryModelRef.Snapshot(type), binding.backend, provider),
            binding.backend,
            provider.schema()
        )
    }

    private suspend fun events(): Queried {
        val queries = ElasticsearchEventQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)
        val binding = queries.binding(type)
        val schemas = EventsQuerySchemas(manifest)
        val provider = DefaultQueryModelSchemaProvider(
            QuerySchemaContext(QueryModelRef.Events(type)),
            listOf(schemas),
            schemas.adapter(type, binding.storage),
            profile = schemas.profile(type),
        )
        val gateway = EventQueryGateways.create(type, binding.backend, provider)
        return Queried(gateway, binding.backend, provider.schema())
    }

    private suspend fun mapped(index: String, path: String): ElasticsearchMappedField =
        ElasticsearchIndexMappingResolver(ElasticsearchFixture.client).refresh(index).fields.getValue(path)

    private suspend fun save(id: String, state: String) {
        val snapshot = SnapshotRecord.of(
            ref = type.ref("tenant", id),
            version = 1,
            schemaFingerprint = "it",
            state = state,
            firstEventTime = 1,
            lastEventTime = 1,
            appendId = "append-1",
        )
        store.save(snapshot).written.assert().isTrue()
    }

    /** The first commit of [id], one `Priced` for each of [bodies]. */
    private fun commit(id: String, vararg bodies: String) = StateEventRecord(
        ref = type.ref("tenant", id),
        version = 1,
        commandId = "c-$id",
        requestId = "r-$id",
        commandType = "${type.context}.${type.name}.Price",
        commitTime = 1,
        events = bodies.map {
            StateEventPayload("${type.context}.${type.name}.Priced", 1, WowJson.mapper.readTree(it))
        },
        appendId = "append-$id",
    )

    /** One index of snapshots, by the tiers of their lines: each id says what its lines are. */
    private suspend fun saveLines() {
        val gold = """{"attrs":{"tier":"gold","colour":"red"},"limits":{"daily":$BEYOND_A_DOUBLE}}"""
        val blueGold = """{"attrs":{"tier":"gold","colour":"blue"}}"""
        val silver = """{"attrs":{"tier":"silver","colour":"red"}}"""
        val untiered = """{"attrs":{"colour":"blue"}}"""
        save("gold-and-silver", state(lines = "$gold,$silver", orders = listOf(gold, silver)))
        save("blue-gold-and-silver", state(lines = "$blueGold,$silver", orders = listOf("$blueGold,$silver")))
        save("all-gold", state(lines = "$gold,$gold", orders = listOf(gold, "")))
        save("silver", state(lines = silver, orders = listOf(silver)))
        save("untiered", state(lines = untiered, orders = listOf(untiered)))
        save("no-lines", state(lines = "", orders = emptyList()))
    }

    private fun state(lines: String, orders: List<String>): String =
        """{"lines":[$lines],"orders":[${orders.joinToString(",") { """{"lines":[$it]}""" }}]}"""

    @Test
    fun `a map in an event's body should be filtered by its strings and listed with its numbers' type`(): Unit =
        runBlocking {
            val sink = ElasticsearchEventSinks.of(ElasticsearchFixture.store()).sinkOf(type.context, type.name)
            sink.prepare()
            val events = events()
            listOf("events.body.tags", "events.body.limits").forEach { path ->
                mapped(eventIndex, path).run {
                    kind.assert().isEqualTo(Property.Kind.Flattened)
                    ignoreAbove.assert().isEqualTo(ElasticsearchSnapshotIndex.KEYWORD_LIMIT)
                }
            }
            sink.write(
                listOf(
                    commit(
                        "gold-then-silver",
                        """{"tags":{"tier":"gold"},"limits":{"daily":$BEYOND_A_DOUBLE}}""",
                        """{"tags":{"tier":"silver"},"limits":{}}""",
                    ),
                    commit("gold", """{"tags":{"tier":"gold"},"limits":{"daily":5}}"""),
                    commit("silver", """{"tags":{"tier":"silver"},"limits":{"daily":5}}"""),
                    commit("untiered", """{"tags":{"colour":"gold"},"limits":{}}"""),
                ),
            )

            val patterns = events.patterns()
            patterns.getValue("events.body.tags.{key}").run {
                types.assert().containsExactly(QueryValueType.STRING)
                filter.operators.assert().contains(*EXACT).doesNotContain(*PRESENCE, FilterOperator.STARTS_WITH)
            }
            patterns.getValue("events.body.limits.{key}").run {
                types.assert().containsExactly(QueryValueType.INTEGER)
                filter.operators.assert().isEmpty()
            }

            events.matches("gold-then-silver", "gold") { "events".elementMatch { "body.tags.tier" eq "gold" } }
            // Some event is not gold, one without a tier among them.
            events.matches("gold-then-silver", "silver", "untiered") {
                "events".elementMatch { "body.tags.tier" ne "gold" }
            }
            events.matches("gold-then-silver", "gold", "silver") {
                "events".elementMatch { "body.tags.tier" isIn listOf("gold", "silver") }
            }
            events.matches("untiered") {
                "events".elementMatch { "body.tags.tier" notIn listOf("gold", "silver") }
            }
            // No event at all is gold.
            events.matches("silver", "untiered") {
                nor { "events".elementMatch { "body.tags.tier" eq "gold" } }
            }
            events.refuses { "events".elementMatch { "body.tags.tier".exists() } }
            events.refuses { "events".elementMatch { "body.tags.tier".isNull() } }
            events.refuses { "events".elementMatch { "body.limits.daily" eq 5 } }

            // What no filter reads is still answered, to its last digit.
            val read = events.records { aggregateId("gold-then-silver") }.single()
            read.path("events").path(0).path("body").path("limits").path("daily").longValue()
                .assert().isEqualTo(BEYOND_A_DOUBLE)
        }

    @Test
    fun `a map in a list's items should be filtered inside each item`(): Unit = runBlocking {
        store.prepare(type)
        val snapshots = snapshots()
        saveLines()

        val patterns = snapshots.patterns()
        listOf("state.lines", "state.orders.lines").forEach { lines ->
            patterns.getValue("$lines.attrs.{key}").run {
                types.assert().containsExactly(QueryValueType.STRING)
                filter.operators.assert().contains(*EXACT).doesNotContain(*PRESENCE, FilterOperator.STARTS_WITH)
            }
            patterns.getValue("$lines.limits.{key}").run {
                types.assert().containsExactly(QueryValueType.INTEGER)
                filter.operators.assert().isEmpty()
            }
        }

        snapshots.matches("gold-and-silver", "blue-gold-and-silver", "all-gold") {
            "state.lines".elementMatch { "attrs.tier" eq "gold" }
        }
        // Both on one line: `blue-gold-and-silver` has a gold line and a red one, which are two.
        snapshots.matches("gold-and-silver", "all-gold") {
            "state.lines".elementMatch {
                "attrs.tier" eq "gold"
                "attrs.colour" eq "red"
            }
        }
        snapshots.matches("gold-and-silver", "blue-gold-and-silver", "silver", "untiered") {
            "state.lines".elementMatch { "attrs.tier" ne "gold" }
        }
        snapshots.matches("gold-and-silver", "blue-gold-and-silver", "all-gold", "silver") {
            "state.lines".elementMatch { "attrs.tier" isIn listOf("gold", "silver") }
        }
        snapshots.matches("untiered") {
            "state.lines".elementMatch { "attrs.tier" notIn listOf("gold", "silver") }
        }
        snapshots.matches("untiered") {
            "state.lines".elementMatch {
                nor {
                    "attrs.tier" eq "gold"
                    "attrs.tier" eq "silver"
                }
            }
        }
        snapshots.matches("silver", "untiered", "no-lines") {
            nor { "state.lines".elementMatch { "attrs.tier" eq "gold" } }
        }
    }

    @Test
    fun `a map in a list within a list should be filtered inside each item of both`(): Unit = runBlocking {
        store.prepare(type)
        val snapshots = snapshots()
        saveLines()

        snapshots.matches("gold-and-silver", "blue-gold-and-silver", "all-gold") {
            "state.orders".elementMatch { "lines".elementMatch { "attrs.tier" eq "gold" } }
        }
        snapshots.matches("gold-and-silver", "blue-gold-and-silver", "silver", "untiered") {
            "state.orders".elementMatch { "lines".elementMatch { "attrs.tier" ne "gold" } }
        }
        snapshots.matches("gold-and-silver", "blue-gold-and-silver", "all-gold", "silver") {
            "state.orders".elementMatch { "lines".elementMatch { "attrs.tier" isIn listOf("gold", "silver") } }
        }
        snapshots.matches("untiered") {
            "state.orders".elementMatch { "lines".elementMatch { "attrs.tier" notIn listOf("gold", "silver") } }
        }
        // Some order holds no gold line: the second of `gold-and-silver`, the empty one of `all-gold`.
        snapshots.matches("gold-and-silver", "all-gold", "silver", "untiered") {
            "state.orders".elementMatch { nor { "lines".elementMatch { "attrs.tier" eq "gold" } } }
        }
        // No order does.
        snapshots.matches("silver", "untiered", "no-lines") {
            nor { "state.orders".elementMatch { "lines".elementMatch { "attrs.tier" eq "gold" } } }
        }
        // One order holds both, each on a line of its own.
        snapshots.matches("blue-gold-and-silver") {
            "state.orders".elementMatch {
                "lines".elementMatch { "attrs.tier" eq "gold" }
                "lines".elementMatch { "attrs.tier" eq "silver" }
            }
        }
    }

    @Test
    fun `presence should be refused on the capped map Wow maps, which misses an over-long value`(): Unit = runBlocking {
        store.prepare(type)
        val snapshots = snapshots()
        mapped(snapshotIndex, "state.lines").kind.assert().isEqualTo(Property.Kind.Nested)
        mapped(snapshotIndex, "state.lines.attrs").run {
            kind.assert().isEqualTo(Property.Kind.Flattened)
            ignoreAbove.assert().isEqualTo(ElasticsearchSnapshotIndex.KEYWORD_LIMIT)
        }
        val longest = "x".repeat(ElasticsearchSnapshotIndex.KEYWORD_LIMIT)
        save("longest", state(lines = """{"attrs":{"tier":"$longest"}}""", orders = emptyList()))
        save("over-long", state(lines = """{"attrs":{"tier":"${longest}x"}}""", orders = emptyList()))

        snapshots.refuses { "state.lines".elementMatch { "attrs.tier".exists() } }
        snapshots.refuses { "state.lines".elementMatch { "attrs.tier".isNull() } }
        snapshots.refuses { "state.lines".elementMatch { "attrs.tier" eq null } }
        snapshots.matches("longest") { "state.lines".elementMatch { "attrs.tier" eq longest } }
        snapshots.matches { "state.lines".elementMatch { "attrs.tier" eq "${longest}x" } }
        snapshots.matches("longest", "over-long") { "state.lines".elementMatch { "attrs.tier" ne "gold" } }
    }

    @Test
    fun `presence should be answered on a map its index keeps uncapped, of numbers too`(): Unit = runBlocking {
        store.prepare(type)
        ElasticsearchFixture.client.indices().putMapping(
            PutMappingRequest.of { it.index(snapshotIndex).withJson(StringReader(UNCAPPED_LINES)) },
        ).await()
        val snapshots = snapshots()
        mapped(snapshotIndex, "state.lines.attrs").ignoreAbove.assert().isNull()
        saveLines()

        val patterns = snapshots.patterns()
        patterns.getValue("state.lines.attrs.{key}").filter.operators.assert().contains(*EXACT, *PRESENCE)
        patterns.getValue("state.lines.limits.{key}").filter.operators.assert()
            .contains(*PRESENCE).doesNotContain(*EXACT)

        snapshots.matches("gold-and-silver", "blue-gold-and-silver", "all-gold", "silver") {
            "state.lines".elementMatch { "attrs.tier".exists() }
        }
        snapshots.matches("untiered") { "state.lines".elementMatch { "attrs.tier".isNull() } }
        snapshots.matches("untiered", "no-lines") {
            nor { "state.lines".elementMatch { "attrs.tier".exists() } }
        }
        snapshots.matches("gold-and-silver", "all-gold") {
            "state.lines".elementMatch { "limits.daily".exists() }
        }
        snapshots.matches("gold-and-silver", "blue-gold-and-silver", "all-gold") {
            "state.lines".elementMatch { "attrs.tier" eq "gold" }
        }
    }

    private companion object {
        const val LIMIT = 20

        /** 2^53 + 1, which a double holds as another number. */
        const val BEYOND_A_DOUBLE = 9_007_199_254_740_993L

        /** The operators an exact match answers, and those presence does. */
        val EXACT = arrayOf(FilterOperator.EQ, FilterOperator.NE, FilterOperator.IN, FilterOperator.NOT_IN)
        val PRESENCE = arrayOf(
            FilterOperator.EXISTS,
            FilterOperator.NOT_EXISTS,
            FilterOperator.IS_NULL,
            FilterOperator.IS_NOT_NULL,
        )

        /** The lines of the state, their maps mapped by hand without the `ignore_above` Wow maps one with. */
        const val UNCAPPED_LINES = """
            { "properties": { "state": { "properties": { "lines": { "type": "nested", "properties": {
                "attrs": { "type": "flattened" }, "limits": { "type": "flattened" } } } } } } }
        """

        val TEXT = mapOf("type" to "string")
        val LONG = mapOf("type" to "integer", "format" to "int64")
        val LINE = properties("attrs" to map(TEXT), "limits" to map(LONG))

        fun properties(vararg of: Pair<String, Any>) = mapOf("type" to "object", "properties" to mapOf(*of))

        fun map(values: Map<String, Any>) = mapOf("type" to "object", "additionalProperties" to values)

        fun list(items: Map<String, Any>) = mapOf("type" to "array", "items" to items)
    }
}
