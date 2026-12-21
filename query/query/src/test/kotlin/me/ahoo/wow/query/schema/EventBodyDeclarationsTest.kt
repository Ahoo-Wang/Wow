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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import org.junit.jupiter.api.Test

/** Which events declare each path of their bodies: a map's keys among them, past the paths it keeps. */
class EventBodyDeclarationsTest {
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
                            EventManifest(
                                "Tagged",
                                aliases = listOf("Labelled"),
                                schema = Manifest.schemaRef("Tagged"),
                            ),
                            EventManifest("Priced", revision = 2, schema = Manifest.schemaRef("Priced")),
                            EventManifest("Noted", revision = 2, schema = Manifest.schemaRef("Noted")),
                            EventManifest("Shaped", schema = Manifest.schemaRef("Shaped")),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "Cart" to mapOf("type" to "object"),
            "Tagged" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "tags" to mapOf("type" to "object", "additionalProperties" to mapOf("type" to "string")),
                ),
            ),
            "Priced" to mapOf("type" to "object", "properties" to mapOf("tags" to mapOf("type" to "object"))),
            "Noted" to mapOf("type" to "object"),
            "Shaped" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "either" to mapOf("oneOf" to listOf(mapOf("type" to "object"), mapOf("type" to "string"))),
                    "rows" to mapOf("type" to "array", "items" to mapOf("type" to "object")),
                    "byKey" to mapOf("type" to "object", "additionalProperties" to mapOf("type" to "object")),
                    "plain" to mapOf("type" to "string"),
                    // Closed, with only a written-only name; a name no query path takes.
                    "closed" to mapOf(
                        "type" to "object",
                        "properties" to mapOf("secret" to mapOf("type" to "string", "writeOnly" to true)),
                    ),
                    "odd" to mapOf("type" to "object", "properties" to mapOf("a.b" to mapOf("type" to "string"))),
                    "kept" to mapOf(
                        "type" to "object",
                        "properties" to mapOf("secret" to mapOf("type" to "string", "writeOnly" to true)),
                        "additionalProperties" to mapOf("type" to "object"),
                    ),
                ),
            ),
        ),
    )

    private val bodies = runBlocking {
        val storage = InMemoryEventQueryStorage({ emptyList() }).binding(type).storage
        QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
            .compile(QuerySchemaContext(type, QueryModel.EVENTS), storage).schema()
    }.eventBodies!!

    private fun declaring(path: String) = bodies.declaring(QueryField(path).toPathTemplate())

    @Test
    fun `a path is declared by the events whose bodies reach it, by their revision, under their stored names`() {
        val tagged = setOf("shop.cart.Tagged", "Labelled", "shop.cart.Labelled")
        declaring("tags").assert().isEqualTo(mapOf(1 to tagged, 2 to setOf("shop.cart.Priced")))
        // A free object declares every path below it (#10159); a body that is one, as an undescribed body is, none.
        declaring("tags.red").assert().isEqualTo(mapOf(1 to tagged, 2 to setOf("shop.cart.Priced")))
        declaring("tags.red.deeper").assert().isEqualTo(mapOf(2 to setOf("shop.cart.Priced")))
        declaring("note").assert().isEmpty()
        declaring("price").assert().isEmpty()
        bodies.events.assert().isEqualTo(QueryField("events"))
    }

    @Test
    fun `a free object is passed through a union, a list, a map and a name a schema keeps, not a value or a removed name`() {
        val shaped = mapOf(1 to setOf("shop.cart.Shaped"))
        listOf("either.a", "rows.a", "byKey.k.a", "kept.k.a", "either.a.b").forEach { path ->
            declaring(path).assert().describedAs(path).isEqualTo(shaped)
        }
        listOf("plain.a", "kept.secret.a", "rows", "closed.a", "odd.a").forEach { path ->
            declaring(path).keys.assert().describedAs(path).isEqualTo(if (path == "rows") setOf(1) else emptySet())
        }
        // An item and a map's key, as a path template holds them.
        fun at(vararg segments: QueryPathSegment) = bodies.declaring(QueryPathTemplate(segments.toList()))
        val item = QueryPathSegment.Item
        at(QueryPathSegment.Property("rows"), item, QueryPathSegment.Property("a")).assert().isEqualTo(shaped)
        at(QueryPathSegment.Property("byKey"), QueryPathSegment.Key(0), QueryPathSegment.Property("a")).assert()
            .isEqualTo(shaped)
        at(QueryPathSegment.Property("either"), item).assert().isEmpty()
        at(QueryPathSegment.Property("byKey"), item).assert().isEmpty()
    }

    @Test
    fun `a root union with a free alternative declares paths below it while a plain free root declares none`(): Unit {
        val unionManifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "cart",
                            state = StateManifest(Manifest.schemaRef("Cart")),
                            events = listOf(
                                EventManifest("Flexible", schema = Manifest.schemaRef("Flexible")),
                                EventManifest("Bare", schema = Manifest.schemaRef("Bare")),
                            ),
                        ),
                    ),
                ),
            ),
            defs = mapOf(
                "Cart" to mapOf("type" to "object"),
                "Flexible" to mapOf(
                    "oneOf" to listOf(
                        mapOf("type" to "object", "properties" to mapOf("sku" to mapOf("type" to "string"))),
                        mapOf("type" to "object"),
                    ),
                ),
                "Bare" to mapOf("type" to "object"),
            ),
        )
        val compiled = runBlocking {
            val storage = InMemoryEventQueryStorage({ emptyList() }).binding(type).storage
            QueryModelCompiler.of(events = EventsQuerySchemas(unionManifest))
                .compile(QuerySchemaContext(type, QueryModel.EVENTS), storage).schema()
        }
        val unionBodies = compiled.eventBodies!!
        unionBodies.declaring(QueryField("sku").toPathTemplate()).assert()
            .isEqualTo(mapOf(1 to setOf("shop.cart.Flexible")))
        unionBodies.declaring(QueryField("other").toPathTemplate()).assert()
            .isEqualTo(mapOf(1 to setOf("shop.cart.Flexible")))
        compiled.field(QueryField("events.body.sku"))!!.bindings.assert().isEmpty()
    }

    @Test
    fun `the keys of a map, past the paths it keeps, are found again`() {
        (0..EventBodyDeclarations.MAX_CACHED_PATHS).forEach { key ->
            declaring("tags.k$key").keys.assert().containsExactly(1, 2)
        }
        declaring("tags.k0").keys.assert().containsExactly(1, 2)
    }
}
