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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import org.junit.jupiter.api.Test

/**
 * Presence is asked of no body path an event past revision 1 declares, a key of a body that is a map included, wherever
 * a query may ask it (#9813); the body itself, which every stored event has, still takes it.
 */
class EventsUpgradedBodyPathsTest {
    private val type = AggregateType("shop", "cart")
    private val events = QueryField("events")

    private fun schema(body: Map<String, Any?>): QueryModelSchema = schema("Priced" to (2 to body))

    /** The schema of the events whose bodies are [bodies], by name, each at its revision. */
    private fun schema(
        vararg bodies: Pair<String, Pair<Int, Map<String, Any?>>>,
        stored: (QueryStorageAdapter) -> QueryStorageAdapter = { it },
    ): QueryModelSchema = runBlocking {
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "cart",
                            state = StateManifest(Manifest.schemaRef("Cart")),
                            events = bodies.map { (name, body) ->
                                EventManifest(name, revision = body.first, schema = Manifest.schemaRef(name))
                            },
                        ),
                    ),
                ),
            ),
            defs = mapOf("Cart" to mapOf("type" to "object")) +
                bodies.associate { (name, body) -> name to mapOf("type" to "object") + body.second },
        )
        val storage = InMemoryEventQueryStorage({ emptyList() }).binding(type).storage.let(stored)
        QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
            .compile(QuerySchemaContext(QueryModelRef.Events(type)), storage).schema()
    }

    private val priced = schema(
        mapOf(
            "properties" to mapOf(
                "price" to mapOf("type" to "object", "properties" to mapOf("net" to mapOf("type" to "integer"))),
                "tags" to mapOf("type" to "array", "items" to mapOf("type" to "string")),
            ),
        ),
    )
    private val keyed = schema(mapOf("additionalProperties" to mapOf("type" to "string")))

    private fun refused(schema: QueryModelSchema, presence: FilterExpression) {
        val count = AggregationMetric.Count("n")
        listOf(
            { QueryAdmission.Trusted.count(CountQuery(ElementMatchFilter(events, presence)), schema) },
            {
                val filtered = listOf(AggregationElement(events, presence))
                QueryAdmission.Trusted.aggregate(AggregationQuery(elements = filtered, metrics = listOf(count)), schema)
            },
            {
                val counted = listOf(AggregationMetric.Count("n", presence))
                QueryAdmission.Trusted.aggregate(
                    AggregationQuery(elements = listOf(AggregationElement(events)), metrics = counted),
                    schema,
                )
            },
        ).forEach { query ->
            assertThrownBy<QuerySchemaValidationException> { query() }.satisfies({
                (it as QuerySchemaValidationException).violation.assert()
                    .isInstanceOf(QueryViolation.UnsupportedCapability::class.java)
            })
        }
    }

    @Test
    fun `presence of an upgraded body path should be refused wherever it is asked`() {
        listOf("body.price", "body.price.net", "body.tags").map { QueryField(it) }.forEach { path ->
            listOf(ExistsFilter(path), NotExistsFilter(path), IsNullFilter(path)).forEach { refused(priced, it) }
        }
        refused(priced, IsEmptyFilter(QueryField("body.tags")))
        refused(keyed, ExistsFilter(QueryField("body.anything")))
    }

    private fun props(vararg of: Pair<String, Map<String, Any?>>) = mapOf(
        "type" to "object",
        "properties" to of.toMap()
    )

    private fun keyed(values: Map<String, Any?>) = mapOf("type" to "object", "additionalProperties" to values)

    private fun array(items: Map<String, Any?>) = mapOf("type" to "array", "items" to items)

    private val text = mapOf("type" to "string")

    private val free = mapOf("type" to "object")

    private fun paths(first: Map<String, Any?>, upgraded: Map<String, Any?>) =
        schema("Added" to (1 to first), "Priced" to (2 to upgraded))

    private fun admitted(schema: QueryModelSchema, path: String) {
        val filter = EqualFilter(QueryField(path), "x")
        QueryAdmission.Trusted.count(CountQuery(ElementMatchFilter(events, filter)), schema)
    }

    private fun searched(of: QueryValueBindings): QueryValueBindings {
        val exact = of.bindings[QueryCapability.EXACT_MATCH] ?: return of
        val bindings = of.bindings + (QueryCapability.FULL_TEXT_TERMS to exact)
        return QueryValueBindings(bindings, of.projectionPath, of.responsePath)
    }

    private fun QueryStorageFacts.copyOf(bindings: Map<QueryPathTemplate, QueryValueBindings>) = QueryStorageFacts(
        bindings = bindings,
        capabilities = capabilities,
        fullProjectionAvailable = fullProjectionAvailable,
        approximateMetrics = approximateMetrics,
        storage = storage,
        provisional = provisional,
    )

    private class Row(
        val first: Map<String, Any?>,
        val upgraded: Map<String, Any?>,
        val refused: String,
        val answered: String,
    )

    /** One rule says which events declare a path, whichever way their bodies reach it (#10131). */
    @Test
    fun `a path an upgraded event reaches through a map or an open value should be refused, and any other answered`() {
        val named = props("m" to props("foo" to text, "bar" to text), "own" to text)
        val nested = props("m" to keyed(props("a" to text)), "own" to text)
        val several = props("m" to array(props("foo" to text)), "own" to text)
        val deep = props("m" to props("foo" to keyed(text)), "own" to text)
        val both = props(
            "x" to props("b" to props("c" to text)) + mapOf("additionalProperties" to keyed(text)),
            "own" to props("c" to props("d" to props("e" to text))),
        )
        listOf(
            Row(named, props("m" to keyed(text)), "body.m.foo", "body.own"),
            Row(named, keyed(text), "body.own", "body.m.foo"),
            Row(named, props("m" to mapOf("description" to "any")), "body.m.foo", "body.own"),
            // A free object holds any name, which a read shows (#10159).
            Row(named, props("m" to free), "body.m.foo", "body.own"),
            Row(named, props("m" to array(free)), "body.m.foo", "body.own"),
            Row(deep, props("m" to props("foo" to free)), "body.m.foo.b", "body.own"),
            Row(deep, props("m" to keyed(free)), "body.m.foo.b", "body.own"),
            Row(named, props("m" to array(keyed(text))), "body.m.foo", "body.own"),
            Row(several, props("m" to array(keyed(text))), "body.m.foo", "body.own"),
            Row(named, props("m" to mapOf("oneOf" to listOf(keyed(text), text))), "body.m.foo", "body.own"),
            Row(deep, props("m" to keyed(props("b" to text))), "body.m.foo.b", "body.m.foo.c"),
            Row(nested, props("m" to props("foo" to props("a" to text))), "body.m.foo.a", "body.m.bar.a"),
            Row(nested, props("m" to keyed(props("a" to text))), "body.m.foo.a", "body.own"),
            Row(named, props("m" to props("foo" to text)), "body.m.foo", "body.m.bar"),
            Row(props("1" to text, "2" to text), props("1" to text), "body.1", "body.2"),
            // Only the upgraded event declares the path, and the other one's map would lend it its storage.
            Row(both, keyed(keyed(keyed(text))), "body.x.b.z", "body.own.c.d.e"),
        ).forEach { row ->
            val schema = paths(row.first, row.upgraded)
            val path = QueryField(row.refused)
            listOf(EqualFilter(path, "x"), ExistsFilter(path), NotExistsFilter(path)).forEach { refused(schema, it) }
            admitted(schema, row.answered)
        }
    }

    @Test
    fun `a search should be offered of the body fields that take one, and not of one an upgraded event declares`() {
        val line = props("text" to text)
        val added = props(
            "m" to props("foo" to text),
            "note" to text,
            "phone" to text + mapOf("x-wow-sensitive" to mapOf("level" to "confidential")),
            "line" to line,
        )
        val bodies = arrayOf(
            "Added" to (1 to added),
            // The same path through an array: in one element scope for one event, in none for the other.
            "Lined" to (1 to props("line" to array(line))),
            "Priced" to (2 to props("m" to keyed(text))),
        )
        // A storage that searches what it compares.
        val schema = schema(*bodies) { storage ->
            object : QueryStorageAdapter {
                override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
                    val facts = storage.facts(logicalSchema)
                    return facts.copyOf(facts.bindings.mapValues { (_, of) -> searched(of) })
                }
            }
        }
        schema.searchFields["events"].orEmpty().map { it.logicalField.path }.assert()
            .contains("events.body.note")
            .doesNotContain("events.body.m.foo", "events.body.phone", "events.body.line.text")
        val scopes = listOf("events.body.phone", "events.body.line.text").map { schema.field(QueryField(it))!! }
        scopes.forEach { field ->
            field.bindings.keys.assert().describedAs(field.logicalField.path).contains(QueryCapability.FULL_TEXT_TERMS)
        }
        scopes[0].comparable.assert().isFalse()
        scopes[1].elementAncestors.assert().isNull()
    }

    @Test
    fun `a path of events at revision 1 alone should take every comparison, beside an upgraded event of other paths`() {
        val prices = props("expiryDate" to mapOf("type" to "integer"), "costSource" to text)
        val date = QueryField("body.expiryDate")
        val compared = AndFilter(
            listOf(
                EqualFilter(QueryField("body.costSource"), "MANUAL"),
                BetweenFilter(date, 1, 2),
                GreaterThanOrEqualFilter(date, 1),
                LessThanOrEqualFilter(date, 2),
            ),
        )
        listOf(schema("Costed" to (1 to prices)), paths(prices, props("note" to text))).forEach { schema ->
            QueryAdmission.Trusted.count(CountQuery(ElementMatchFilter(events, compared)), schema)
        }
    }

    @Test
    fun `presence of the body itself should be answered, a map's too`() {
        val body = ElementMatchFilter(events, ExistsFilter(QueryField("body")))
        listOf(priced, keyed).forEach { QueryAdmission.Trusted.count(CountQuery(body), it) }
    }
}
