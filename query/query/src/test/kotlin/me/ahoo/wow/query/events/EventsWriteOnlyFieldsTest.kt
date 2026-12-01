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

package me.ahoo.wow.query.events

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.json.QueryJson
import me.ahoo.wow.query.mask.SchemaMasker
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import tools.jackson.databind.node.ObjectNode

/**
 * The events model reads `events[].body` as the union of its aggregate's event bodies (#7711, D503 ⑫): a name one
 * event marks write-only is no query field of the events model, for any of its events, even where another event
 * declares the name readable. A condition, an order, a group or a cursor on it would compare or answer the write-only
 * value of the event that removes it, since a stored body does not say which event's schema reads it at that path.
 */
class EventsWriteOnlyFieldsTest {
    private val type = AggregateType("shop", "card")

    /** `Issued` marks `pin` write-only, `PinShown` declares it readable; both declare `holder` readable. */
    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "card",
                        state = StateManifest(Manifest.schemaRef("Card")),
                        events = listOf(
                            EventManifest("Issued", schema = Manifest.schemaRef("Issued")),
                            EventManifest("PinShown", schema = Manifest.schemaRef("PinShown")),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "Card" to mapOf("type" to "object"),
            "Issued" to body("pin" to mapOf("type" to "string", "writeOnly" to true), "holder" to STRING),
            "PinShown" to body("pin" to STRING, "holder" to STRING),
        ),
    )

    private val schema: QueryModelSchema = compiled()

    private fun compiled(): QueryModelSchema = runBlocking {
        val binding = InMemoryEventQueryStorage({ emptyList() }).binding(type)
        QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
            .compile(QuerySchemaContext(type, QueryModel.EVENTS), binding.storage)
            .schema()
    }

    /** Admits each of a filter, a sort, a terms group and a keyset cursor on body path [field]: each's error code. */
    private fun admitted(field: String): Map<String, String?> {
        val filter = """{"op":"element-match","field":"events","predicate":{"op":"eq","field":"body.$field","value":"1"}}"""
        val sort = """[{"field":"events.body.$field","direction":"asc"}]"""
        val count = read<CountQuery>("""{"filter":$filter}""")
        val list = read<ListQuery>("""{"sort":$sort}""")
        val aggregation = read<AggregationQuery>(
            """{"elements":[{"path":"events"}],"groupBy":[{"type":"terms","field":"body.$field","alias":"g"}],""" +
                """"metrics":[{"type":"count","alias":"n"}]}""",
        )
        val cursor = read<CursorQuery>("""{"sort":$sort}""")
        val queries = mapOf<String, () -> Unit>(
            "a filter" to { QueryAdmission.Trusted.count(count, schema) },
            "a sort" to { QueryAdmission.Trusted.list(list, schema) },
            "a terms aggregation" to { QueryAdmission.Trusted.aggregate(aggregation, schema) },
            "a keyset cursor" to { QueryAdmission.Trusted.cursor(cursor, schema) },
        )
        return queries.mapValues { (_, admit) ->
            runCatching { admit() }.exceptionOrNull()?.let { (it as QuerySchemaValidationException).violation?.code }
        }
    }

    @Test
    fun `an aggregate one of whose events marks a name write-only is taken, its events no union`() {
        // Each record's body is masked by its own event's schema, so the model's variants are no union a removal is
        // below: the model is built, and each body's own write-only name is removed by its own event's schema.
        assertDoesNotThrow { compiled() }
    }

    @Test
    fun `a name one event marks write-only is no field of the events model for any event`() {
        admitted("pin").assert().isEqualTo(
            listOf("a filter", "a sort", "a terms aggregation", "a keyset cursor")
                .associateWith { QueryErrorCodes.UNKNOWN_FIELD },
        )
        // A name both events declare readable is a field, as before: a condition and a group on it are admitted, and
        // an order or a cursor on a body path is refused for what it is, not as an unknown field.
        admitted("holder").assert().isEqualTo(
            mapOf(
                "a filter" to null,
                "a sort" to QueryErrorCodes.ELEMENT_SCOPE_REQUIRED,
                "a terms aggregation" to null,
                "a keyset cursor" to QueryErrorCodes.UNSUPPORTED_CAPABILITY,
            ),
        )
    }

    @Test
    fun `the model's own walk of a record removes a name any event removes, failing closed`() {
        // The gateway masks each body by its own event's schema; the model's walk over the events' union, which no
        // gateway runs, cannot tell the events apart, so it removes a name any of them removes.
        val record = WowJson.mapper.readTree(
            """{"events":[{"name":"shop.card.Issued","body":{"pin":"1234","holder":"a"}},""" +
                """{"name":"shop.card.PinShown","body":{"pin":"5678","holder":"b"}}]}""",
        ) as ObjectNode
        val events = checkNotNull(SchemaMasker.create(schema, prunes = false)).mask(record)["events"]
        val bodies: List<String> = events.values().map { it["body"].toString() }
        bodies.assert().containsExactly("""{"holder":"a"}""", """{"holder":"b"}""")
    }

    private companion object {
        val STRING = mapOf("type" to "string")

        fun body(vararg properties: Pair<String, Any?>) =
            mapOf("type" to "object", "properties" to mapOf(*properties))

        inline fun <reified Q : Any> read(json: String): Q = QueryJson.mapper.readValue(json, Q::class.java)
    }
}
