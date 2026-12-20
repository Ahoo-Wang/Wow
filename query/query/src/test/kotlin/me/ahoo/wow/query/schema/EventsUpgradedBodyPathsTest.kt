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
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsNullFilter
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

    private fun schema(body: Map<String, Any?>): QueryModelSchema = runBlocking {
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "cart",
                            state = StateManifest(Manifest.schemaRef("Cart")),
                            events = listOf(
                                EventManifest("Priced", revision = 2, schema = Manifest.schemaRef("Priced")),
                            ),
                        ),
                    ),
                ),
            ),
            defs = mapOf("Cart" to mapOf("type" to "object"), "Priced" to mapOf("type" to "object") + body),
        )
        val storage = InMemoryEventQueryStorage({ emptyList() }).binding(type).storage
        QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
            .compile(QuerySchemaContext(type, QueryModel.EVENTS), storage).schema()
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

    @Test
    fun `presence of the body itself should be answered, a map's too`() {
        val body = ElementMatchFilter(events, ExistsFilter(QueryField("body")))
        listOf(priced, keyed).forEach { QueryAdmission.Trusted.count(CountQuery(body), it) }
    }
}
