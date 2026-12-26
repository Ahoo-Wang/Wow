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

import co.elastic.clients.json.JsonpUtils
import co.elastic.clients.json.jackson.JacksonJsonpMapper
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.dsl.FilterDsl
import me.ahoo.wow.api.query.dsl.filter
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.elasticsearch.query.ElasticsearchFilterCompiler
import me.ahoo.wow.elasticsearch.query.ElasticsearchIndexMapping
import me.ahoo.wow.elasticsearch.query.compile
import me.ahoo.wow.elasticsearch.query.typeMappingOf
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.descriptor.DynamicFieldDescriptor
import me.ahoo.wow.query.events.EventQueryGateways
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryStorageType
import me.ahoo.wow.query.schema.QueryValueBindings
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A map is one `flattened` field, whose keys no mapping lists, and one below an array (an event's body, an item of a
 * list of the state) lies in that array's `nested` mapping: its keys are bound there (#10790), a string's that is no
 * date to an exact match, and the descriptor lists each map a query can read, with no operator where none applies.
 */
class ElasticsearchNestedFlattenedMapsTest {
    private val snapshots = Indexed(QueryModel.SNAPSHOT)
    private val events = Indexed(QueryModel.EVENTS)

    /** Every array of the model whose elements hold the maps, and the record's own state, which lies in none. */
    private val maps = listOf(
        Maps(events, "events[].body", scope = "events"),
        Maps(snapshots, "state.lines[]", scope = "state.lines"),
        Maps(snapshots, "state.orders[].lines[]", scope = "state.orders.lines"),
        Maps(snapshots, "state", scope = null),
    )

    @Test
    fun `a key of strings should bind an exact match alone, in the innermost nested mapping of its map`() {
        maps.forEach { (index, holder, scope) ->
            // A key of several strings indexes each of them as its value.
            listOf("attrs", "labels").forEach { map ->
                val path = "$holder.$map.{key}"
                val bound = index.bindings(path)
                bound.bindings.keys.assert().describedAs(path).containsExactly(QueryCapability.EXACT_MATCH)
                val binding = bound.bindings.getValue(QueryCapability.EXACT_MATCH)
                binding.physicalPath.assert().describedAs(path).isEqualTo(template(path.replace("[]", "")))
                binding.physicalScope?.path.assert().describedAs(path).isEqualTo(scope)
                binding.storageTypes.assert().isEqualTo(setOf(QueryStorageType("flattened")))
                bound.projectionPath.assert().describedAs(path).isEqualTo(template(path))
                bound.responsePath.assert().describedAs(path).isEqualTo(template(path))
            }
        }
    }

    @Test
    fun `a key of numbers or of dates should bind nothing and stay readable`() {
        maps.forEach { (index, holder) ->
            listOf("limits", "prices", "days").forEach { map ->
                val path = "$holder.$map.{key}"
                val bound = index.bindings(path)
                bound.bindings.assert().describedAs(path).isEmpty()
                bound.projectionPath.assert().describedAs(path).isEqualTo(template(path))
                val named = QueryField(path.replace("[]", "").replace("{key}", "daily"))
                val field = checkNotNull(index.schema.field(named))
                field.capabilities.assert().describedAs(path).isEmpty()
                field.projectionField.assert().describedAs(path).isNotNull()
            }
        }
    }

    @Test
    fun `presence should be bound only where the mapping drops no value, of numbers and dates too`() {
        listOf(Indexed(QueryModel.EVENTS, UNCAPPED) to maps[0], Indexed(QueryModel.SNAPSHOT, UNCAPPED) to maps[2])
            .forEach { (index, map) ->
                index.bindings("${map.holder}.attrs.{key}").bindings.keys.assert()
                    .containsExactly(QueryCapability.PRESENCE, QueryCapability.EXACT_MATCH)
                listOf("limits", "prices", "days").forEach { other ->
                    val bound = index.bindings("${map.holder}.$other.{key}").bindings
                    bound.keys.assert().containsExactly(QueryCapability.PRESENCE)
                    bound.values.single().physicalScope?.path.assert().isEqualTo(map.scope)
                }
            }
    }

    @Test
    fun `a map its index maps otherwise should bind nothing`() {
        val objects = Indexed(QueryModel.SNAPSHOT, """{ "type": "object", "dynamic": false }""")
        listOf("state.lines[]", "state.orders[].lines[]", "state").forEach { holder ->
            objects.bindings("$holder.attrs.{key}").bindings.assert().describedAs(holder).isEmpty()
        }
    }

    @Test
    fun `a map should take no filter where its array is not nested, or a nested mapping holds no array`() {
        val patterns = snapshots.patterns()
        // `parcels` is an array mapped as an object: Elasticsearch cannot tell its elements apart.
        patterns.getValue("state.parcels.attrs.{key}").filter.operators.assert().isEmpty()
        snapshots.refuses { "state.parcels".elementMatch { "attrs.tier" eq "gold" } }
        assertThrows<QuerySchemaValidationException> { snapshots.compiled { "state.parcels.attrs.tier" eq "gold" } }
            .violation.assert().isInstanceOf(QueryViolation.ElementScopeRequired::class.java)
        // `header` is an object mapped as `nested`: no query of the record reads what is below it.
        snapshots.bindings("state.header.attrs.{key}").bindings.assert().isEmpty()
        patterns.getValue("state.header.attrs.{key}").filter.operators.assert().isEmpty()
        snapshots.refuses { "state.header.attrs.tier" eq "gold" }
        // `rows` is a list of maps (`List<Map<String, Long>>`), mapped `flattened` directly (not `nested`):
        // absent from `elements`, listed in `fields` as an array and in `dynamic` for exact-number reading.
        val descriptor = snapshots.descriptor()
        descriptor.elements.map { it.path }.assert().doesNotContain("state.rows")
        descriptor.fields.first { it.path == "state.rows" }.kind.assert().isEqualTo(QueryValueKind.ARRAY)
        patterns.getValue("state.rows.{key}").run {
            types.assert().containsExactly(QueryValueType.INTEGER)
            filter.operators.assert().isEmpty()
        }
        patterns.getValue("state.rowLabels.{key}").run {
            types.assert().containsExactly(QueryValueType.STRING)
            filter.operators.assert().isEmpty()
        }
    }

    @Test
    fun `the descriptor should list every map, with operators for strings and none for numbers and dates`() {
        maps.groupBy { it.index }.forEach { (index, held) ->
            val patterns = index.patterns()
            held.map { it.holder.replace("[]", "") }.forEach { holder ->
                patterns.getValue("$holder.attrs.{key}").run {
                    types.assert().containsExactly(QueryValueType.STRING)
                    filter.operators.assert().describedAs(pattern).containsExactlyInAnyOrder(
                        FilterOperator.EQ,
                        FilterOperator.NE,
                        FilterOperator.IN,
                        FilterOperator.NOT_IN,
                        FilterOperator.IS_EMPTY_STRING,
                    )
                    sort.paged.assert().isFalse()
                    aggregate.assert().isNull()
                }
                // Listed for their types: a client must not round the numbers it reads there.
                mapOf(
                    "limits" to QueryValueType.INTEGER,
                    "prices" to QueryValueType.DECIMAL,
                    "days" to QueryValueType.STRING,
                ).forEach { (map, type) ->
                    patterns.getValue("$holder.$map.{key}").run {
                        types.assert().describedAs(pattern).containsExactly(type)
                        filter.operators.assert().describedAs(pattern).isEmpty()
                        sort.paged.assert().isFalse()
                        aggregate.assert().isNull()
                    }
                }
            }
        }
    }

    @Test
    fun `a condition on a key should be asked inside the elements of its array`() {
        val gold = term("state.lines.attrs.tier", "gold")
        val silver = term("state.lines.attrs.tier", "silver")
        val either = """{"terms":{"state.lines.attrs.tier":["gold","silver"]}}"""
        snapshots.compiles(nested("state.lines", gold)) {
            "state.lines".elementMatch { "attrs.tier" eq "gold" }
        }
        snapshots.compiles(nested("state.lines", either)) {
            "state.lines".elementMatch { "attrs.tier" isIn listOf("gold", "silver") }
        }
        snapshots.compiles(nested("state.lines", not(gold))) {
            "state.lines".elementMatch { "attrs.tier" ne "gold" }
        }
        snapshots.compiles(nested("state.lines", not(either))) {
            "state.lines".elementMatch { "attrs.tier" notIn listOf("gold", "silver") }
        }
        snapshots.compiles(nested("state.lines", not(gold, silver))) {
            "state.lines".elementMatch {
                nor {
                    "attrs.tier" eq "gold"
                    "attrs.tier" eq "silver"
                }
            }
        }
        // No line at all is gold, rather than some line that is not.
        snapshots.compiles(not(nested("state.lines", gold))) {
            nor { "state.lines".elementMatch { "attrs.tier" eq "gold" } }
        }
    }

    @Test
    fun `a condition on a key two arrays down should be asked in both, by its absolute path`() {
        val gold = term("state.orders.lines.attrs.tier", "gold")
        snapshots.compiles(nested("state.orders", nested("state.orders.lines", gold))) {
            "state.orders".elementMatch { "lines".elementMatch { "attrs.tier" eq "gold" } }
        }
        snapshots.compiles(nested("state.orders", nested("state.orders.lines", not(gold)))) {
            "state.orders".elementMatch { "lines".elementMatch { "attrs.tier" ne "gold" } }
        }
        snapshots.compiles(nested("state.orders", not(nested("state.orders.lines", gold)))) {
            "state.orders".elementMatch { nor { "lines".elementMatch { "attrs.tier" eq "gold" } } }
        }
        snapshots.compiles(not(nested("state.orders", nested("state.orders.lines", gold)))) {
            nor { "state.orders".elementMatch { "lines".elementMatch { "attrs.tier" eq "gold" } } }
        }
    }

    /** Admission adds which events declare the path, so each condition is one part of its `nested` query. */
    @Test
    fun `a condition on a key of an event's body should be asked inside the events`() {
        val gold = term("events.body.attrs.tier", "gold")
        val either = """{"terms":{"events.body.attrs.tier":["gold","silver"]}}"""
        fun inside(block: FilterDsl.() -> Unit) = events.compiled { "events".elementMatch(block) }
            .also { it.assert().startsWith("""{"nested":{"path":"events",""") }
        inside { "body.attrs.tier" eq "gold" }.assert().contains(gold).doesNotContain("must_not")
        inside { "body.attrs.tier" isIn listOf("gold", "silver") }.assert().contains(either).doesNotContain("must_not")
        inside { "body.attrs.tier" ne "gold" }.assert().contains(not(gold))
        inside { "body.attrs.tier" notIn listOf("gold", "silver") }.assert().contains(not(either))
        events.compiled { nor { "events".elementMatch { "body.attrs.tier" eq "gold" } } }.assert()
            .startsWith("""{"bool":{"must_not":[{"nested":{"path":"events",""").contains(gold)
    }

    @Test
    fun `presence should be asked inside the elements where the mapping drops no value, and else be refused`() {
        val exists = """{"exists":{"field":"state.lines.attrs.tier"}}"""
        val uncapped = Indexed(QueryModel.SNAPSHOT, UNCAPPED)
        uncapped.compiles(nested("state.lines", exists)) { "state.lines".elementMatch { "attrs.tier".exists() } }
        uncapped.compiles(nested("state.lines", not(exists))) { "state.lines".elementMatch { "attrs.tier".isNull() } }
        listOf<FilterDsl.() -> Unit>(
            { "attrs.tier".exists() },
            { "attrs.tier".notExists() },
            { "attrs.tier".isNull() },
            { "attrs.tier".isNotNull() },
            { "attrs.tier" eq null },
            { "limits.daily".exists() },
        ).forEach { presence -> snapshots.refuses { "state.lines".elementMatch(presence) } }
        events.refuses { "events".elementMatch { "body.attrs.tier".exists() } }
    }

    @Test
    fun `what a flattened key cannot answer should be refused`() {
        listOf<FilterDsl.() -> Unit>(
            { "attrs.tier".startsWithText("go") },
            { "attrs.tier".containsText("ol") },
            { "attrs.tier" gt "gold" },
            { "limits.daily" eq 5 },
            { "limits.daily" gt 5 },
            { "prices.unit" eq 5 },
            // Compared as its instant, a date would never equal the text the key holds.
            { "days.due" eq "2026-01-01" },
            { "days.due" ne "2026-01-01" },
        ).forEach { condition ->
            snapshots.refuses { "state.lines".elementMatch(condition) }
            snapshots.refuses { "state.orders".elementMatch { "lines".elementMatch(condition) } }
        }
        events.refuses { "events".elementMatch { "body.attrs.tier".startsWithText("go") } }
        events.refuses { "events".elementMatch { "body.limits.daily" eq 5 } }
    }

    /** The maps [holder] holds in the model of [index], in the nested mapping [scope]. */
    private data class Maps(val index: Indexed, val holder: String, val scope: String?)

    /** The [model] of [TYPE] over the index Wow creates, each of its maps mapped as [map]. */
    private class Indexed(private val model: QueryModel, map: String = CAPPED) {
        private val mapping = ElasticsearchIndexMapping.from("index", typeMappingOf(mappingOf(model, map)))
        private val ref: QueryModelRef =
            if (model == QueryModel.EVENTS) QueryModelRef.Events(TYPE) else QueryModelRef.Snapshot(TYPE)
        private val context = QuerySchemaContext(ref)
        private val storage = object : QueryStorageAdapter {
            override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts =
                ElasticsearchQuerySchemaAdapter.facts(logicalSchema, mapping, model)
        }
        private val provider = if (model == QueryModel.EVENTS) {
            val schemas = EventsQuerySchemas(MANIFEST)
            DefaultQueryModelSchemaProvider(
                context,
                listOf(schemas),
                schemas.adapter(TYPE, storage),
                profile = schemas.profile(TYPE),
            )
        } else {
            DefaultQueryModelSchemaProvider(context, listOf(ManifestQuerySchemaSource(MANIFEST)), storage)
        }

        val schema: QueryModelSchema = runBlocking { provider.schema() }

        /** What the mapping serves at the logical [path]. */
        fun bindings(path: String): QueryValueBindings =
            runBlocking { storage.facts(schema.definition) }.bindings.getValue(template(path))

        /** The descriptor, as the query route answers it. */
        fun descriptor() = runBlocking {
            // The descriptor reads the schema alone; the backend only satisfies the gateway.
            val backend = checkNotNull(InMemoryQueryStorage().binding(TYPE)).backend
            val gateway = if (model == QueryModel.EVENTS) {
                EventQueryGateways.create(TYPE, backend, provider)
            } else {
                DefaultQueryGateway(QueryModelRef.Snapshot(TYPE), backend, provider)
            }
            gateway.describe(QueryEntry.HTTP, QueryCaller.IN_PROCESS, DEFAULT_LIST_SIZE)
        }

        /** The descriptor's `dynamic` patterns, as the query route answers them. */
        fun patterns(): Map<String, DynamicFieldDescriptor> = descriptor().dynamic.associateBy { it.pattern }

        /** The Elasticsearch query of the filter [block] builds, as JSON. */
        fun compiled(block: FilterDsl.() -> Unit): String =
            json(JsonpUtils.toJsonString(ElasticsearchFilterCompiler.compile(filter(block), schema), JSONP_MAPPER))

        fun compiles(expected: String, block: FilterDsl.() -> Unit) {
            compiled(block).assert().isEqualTo(json(expected))
        }

        fun refuses(block: FilterDsl.() -> Unit) {
            assertThrows<QuerySchemaValidationException> { compiled(block) }.violation.assert()
                .isInstanceOf(QueryViolation.UnsupportedCapability::class.java)
        }
    }

    private companion object {
        val TYPE = AggregateType("shop", "order")
        val JSONP_MAPPER = JacksonJsonpMapper()
        const val DEFAULT_LIST_SIZE = 20

        /** A map as Wow maps it, and as a mapping put by hand may. */
        const val CAPPED = """{ "type": "flattened", "ignore_above": ${ElasticsearchSnapshotIndex.KEYWORD_LIMIT} }"""
        const val UNCAPPED = """{ "type": "flattened" }"""

        /** What the index maps of a payload before its fields are: the place the fields go to. */
        const val UNMAPPED_STATE = """"state": { "type": "object", "dynamic": false }"""
        const val UNMAPPED_BODY = """"body": { "type": "object", "dynamic": false }"""

        private val TEXT = mapOf("type" to "string")

        private fun map(values: Map<String, Any>) = mapOf("type" to "object", "additionalProperties" to values)

        private fun list(items: Map<String, Any>) = mapOf("type" to "array", "items" to items)

        private fun properties(of: Map<String, Any>) = mapOf("type" to "object", "properties" to of)

        /** The maps each holder has: of strings, of lists of strings, of `Long`s, of `BigDecimal`s and of dates. */
        private val MAPS: Map<String, Any> = mapOf(
            "attrs" to map(TEXT),
            "labels" to map(list(TEXT)),
            "limits" to map(mapOf("type" to "integer", "format" to "int64")),
            "prices" to map(mapOf("type" to "number")),
            "days" to map(mapOf("type" to "string", "format" to "date")),
        )

        val MANIFEST = Manifest(
            contexts = listOf(
                ContextManifest(
                    TYPE.context,
                    aggregates = listOf(
                        AggregateManifest(
                            TYPE.name,
                            state = StateManifest(Manifest.schemaRef("State")),
                            events = listOf(EventManifest("Priced", schema = Manifest.schemaRef("Priced"))),
                        ),
                    ),
                ),
            ),
            defs = mapOf(
                "State" to properties(
                    MAPS + mapOf(
                        "lines" to list(properties(MAPS)),
                        "orders" to list(properties(mapOf("lines" to list(properties(MAPS))))),
                        "parcels" to list(properties(MAPS)),
                        "header" to properties(MAPS),
                        "rows" to list(map(mapOf("type" to "integer", "format" to "int64"))),
                        "rowLabels" to list(map(TEXT)),
                    ),
                ),
                "Priced" to properties(MAPS),
            ),
        )

        /** The mapping of [model]'s index, its payload's maps each mapped as [map]. */
        fun mappingOf(model: QueryModel, map: String): String {
            val maps = MAPS.keys.joinToString { """"$it": $map""" }
            val (index, unmapped, fields) = if (model == QueryModel.EVENTS) {
                Triple(ElasticsearchEventIndex.MAPPINGS, UNMAPPED_BODY, maps)
            } else {
                val state = """
                    $maps,
                    "lines": { "type": "nested", "properties": { $maps } },
                    "orders": { "type": "nested", "properties": {
                      "lines": { "type": "nested", "properties": { $maps } }
                    } },
                    "parcels": { "properties": { $maps } },
                    "header": { "type": "nested", "properties": { $maps } },
                    "rows": $map,
                    "rowLabels": $map
                """.trimIndent()
                Triple(ElasticsearchSnapshotIndex.MAPPINGS, UNMAPPED_STATE, state)
            }
            check(unmapped in index) { "The $model index no longer maps its payload as expected" }
            return index.replace(unmapped, """${unmapped.dropLast(1)}, "properties": { $fields } }""")
        }

        /** [path] as a schema holds it: `[]` for the elements of an array, `{key}` for a key of a map. */
        fun template(path: String): QueryPathTemplate {
            var keys = 0
            return QueryPathTemplate(
                path.split('.').flatMap { part ->
                    when {
                        part == "{key}" -> listOf(QueryPathSegment.Key(keys++))
                        part.endsWith("[]") ->
                            listOf(QueryPathSegment.Property(part.removeSuffix("[]")), QueryPathSegment.Item)
                        else -> listOf(QueryPathSegment.Property(part))
                    }
                },
            )
        }

        /** [text] written as one JSON text is written, so that two that say the same are equal. */
        fun json(text: String): String = WowJson.mapper.readTree(text).toString()

        fun term(field: String, value: String): String = """{"term":{"$field":{"value":"$value"}}}"""

        fun nested(path: String, query: String): String = """{"nested":{"path":"$path","query":$query}}"""

        fun not(vararg queries: String): String = """{"bool":{"must_not":[${queries.joinToString(",")}]}}"""
    }
}
