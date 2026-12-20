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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.json.QueryJson
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test

/**
 * A free object of an event's body (`{"type": "object"}`, an `ObjectNode`) may hold any name, and a read shows what it
 * holds: a condition on a path below it is asked of that event as of one that names the path (#10159).
 */
class FreeObjectBodyPathsTest {
    private val type = AggregateType("shop", "cart")
    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "cart",
                        state = StateManifest(Manifest.schemaRef("Cart")),
                        events = listOf(
                            EventManifest("Marked", schema = Manifest.schemaRef("Marked")),
                            EventManifest("Tagged", schema = Manifest.schemaRef("Tagged")),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "Cart" to mapOf("type" to "object"),
            "Marked" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "m" to mapOf("type" to "object", "properties" to mapOf("foo" to mapOf("type" to "string"))),
                ),
            ),
            "Tagged" to mapOf("type" to "object", "properties" to mapOf("m" to mapOf("type" to "object"))),
        ),
    )

    private fun stream(id: String, name: String, body: String) = EventStreamRecord(
        ref = type.ref(TENANT, id),
        version = 1,
        commandId = "cmd-$id",
        requestId = "req-$id",
        commandType = "shop.cart.Note",
        commitTime = 1000L,
        events = listOf(EventRecord("shop.cart.$name", 1, body)),
        scope = Scope("alice", "s-1"),
        access = AccessValues.ofStream(emptyMap(), Scope("alice", "s-1")),
    )

    private val streams = listOf(
        stream("marked", "Marked", """{"m":{"foo":"x"}}"""),
        stream("tagged", "Tagged", """{"m":{"foo":"x"}}"""),
        stream("untagged", "Tagged", """{"m":{}}"""),
    )

    private fun gateway(): QueryGateway {
        val binding = InMemoryEventQueryStorage({ asked -> streams.filter { it.ref.type == asked } }).binding(type)
        return EventQueryGateways.create(
            type,
            binding.backend,
            QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
                .compile(QuerySchemaContext(type, QueryModel.EVENTS), binding.storage),
            masks = PayloadMasks(manifest),
        )
    }

    private fun ids(predicate: String): List<String> = runBlocking {
        val filter = """{"op":"element-match","field":"events","predicate":$predicate}"""
        gateway().list(QueryJson.mapper.readValue("""{"filter":$filter,"limit":10}""", ListQuery::class.java), caller)
            .toList().map { it["aggregateId"].asString() }.sorted()
    }

    private fun foo(op: String) = ids("""{"op":"$op","field":"body.m.foo","value":"x"}""")

    @Test
    fun `a path below a free object should be read on the event that holds it, as a read shows it`() {
        foo("eq").assert().containsExactly("marked", "tagged")
        foo("ne").assert().containsExactly("untagged")
        ids("""{"op":"exists","field":"body.m.foo"}""").assert().containsExactly("marked", "tagged")
        ids("""{"op":"not-exists","field":"body.m.foo"}""").assert().containsExactly("untagged")
        ids("""{"op":"is-null","field":"body.m.foo"}""").assert().containsExactly("untagged")
    }

    private companion object {
        const val TENANT = "t-1"
        val caller = QueryCaller(Caller(tenantId = TENANT), entry = QueryEntry.HTTP)
    }
}
