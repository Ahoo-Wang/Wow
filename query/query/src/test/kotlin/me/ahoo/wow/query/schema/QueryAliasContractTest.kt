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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorageAdapter
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.EventFields
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.Test

/**
 * The reader refuses exactly the aliases the build refuses (#7577). Each shape of `manifest-tools`'s
 * `QueryAliasShapesTest`, its `$defs` as the build writes them beside the build's verdict, is the fixture
 * `manifest/query-aliases.json` (a copy [ManifestFixturesTest] holds). Each is compiled into the query models that
 * hold it, a state's snapshot model or each aggregate's `events` model, and they fail exactly where the build failed:
 * a shape the build lets through is one no query of the aggregate fails on, and one it refuses is one every query
 * would have failed on. The system fields the build checks beside a model's payload are the fixture
 * `manifest/query-alias-system-fields.json`, held equal to the fields the reader's profiles give a compiled model.
 */
class QueryAliasContractTest {
    private class Shape(
        val model: String,
        val roots: List<String>,
        val refused: Boolean,
        val access: List<String>,
        val aggregatePerRoot: Boolean,
        val defs: Map<String, Any?>,
    )

    @Suppress("UNCHECKED_CAST")
    private fun fixture(name: String): Map<String, Any?> {
        val text = checkNotNull(javaClass.classLoader.getResource("manifest/$name")).readText()
        return WowJson.mapper.readValue(text, Map::class.java) as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private val shapes: Map<String, Shape> = fixture("query-aliases.json").mapValues { (_, value) ->
        val shape = value as Map<String, Any?>
        Shape(
            model = shape["model"] as String,
            roots = shape["roots"] as List<String>,
            refused = shape["refused"] as Boolean,
            access = shape["access"] as List<String>,
            aggregatePerRoot = shape["aggregatePerRoot"] as Boolean,
            defs = shape["defs"] as Map<String, Any?>,
        )
    }

    private fun aggregate(name: String, state: String, events: List<String>, access: List<String>) = AggregateManifest(
        name,
        state = StateManifest(Manifest.schemaRef(state)),
        events = events.map { EventManifest(it.substringAfterLast('.'), schema = Manifest.schemaRef(it)) },
        access = access.map { AccessAttributeManifest(it, AccessAttributeManifest.Type.STRING) },
    )

    /** The aggregates holding [shape]'s roots: one, as its state or its events, or one per root's event. */
    private fun aggregates(shape: Shape): List<AggregateManifest> = when {
        shape.model != EVENTS -> listOf(aggregate(TYPE.name, shape.roots.single(), emptyList(), shape.access))
        shape.aggregatePerRoot -> shape.roots.mapIndexed { index, root ->
            aggregate("${TYPE.name}$index", root, listOf(root), shape.access)
        }
        else -> listOf(aggregate(TYPE.name, shape.roots.first(), shape.roots, shape.access))
    }

    private fun manifest(aggregates: List<AggregateManifest>, defs: Map<String, Any?>) =
        Manifest(contexts = listOf(ContextManifest(TYPE.context, aggregates = aggregates)), defs = defs)

    private suspend fun snapshotModel(manifest: Manifest, type: AggregateType): QueryModelSchema =
        DefaultQueryModelSchemaProvider(
            QuerySchemaContext(QueryModelRef.Snapshot(type)),
            listOf(ManifestQuerySchemaSource(manifest)),
            InMemoryQueryStorageAdapter,
        ).schema()

    private suspend fun eventsModel(manifest: Manifest, type: AggregateType): QueryModelSchema {
        val storage = InMemoryEventQueryStorage({ emptyList() }).binding(type).storage
        return QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
            .compile(QuerySchemaContext(QueryModelRef.Events(type)), storage).schema()
    }

    /** Why a model that holds [shape] fails to compile, or null when each compiles. */
    private suspend fun failure(shape: Shape): Throwable? = runCatching {
        val aggregates = aggregates(shape)
        val manifest = manifest(aggregates, shape.defs)
        aggregates.forEach { aggregate ->
            val type = AggregateType(TYPE.context, aggregate.name)
            if (shape.model == EVENTS) eventsModel(manifest, type) else snapshotModel(manifest, type)
        }
    }.exceptionOrNull()

    @Test
    fun `the reader refuses exactly the aliases the build refuses`() = runTest {
        shapes.keys.assert().contains(
            "two places",
            "a map",
            "two events under two names",
            "a writeOnly second place",
            "a state alias across two events under two names",
            "an events alias in a state at two places and a map",
        )
        shapes.forEach { (name, shape) ->
            val failure = failure(shape)
            (failure != null).assert().describedAs("$name: ${failure?.message}").isEqualTo(shape.refused)
            if (shape.refused) failure?.message.orEmpty().lowercase().assert().describedAs(name).contains("alias")
        }
    }

    @Test
    fun `a shared class's state alias is active in the snapshot model and absent in the events model, and vice versa`() =
        runTest {
            val item = mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "productId" to mapOf(
                        "type" to "string",
                        "x-wow-alias" to listOf("state.items.sku", "events.body.items.sku"),
                    ),
                ),
            )
            val state = mapOf(
                "type" to "object",
                "properties" to mapOf("items" to mapOf("type" to "array", "items" to mapOf("\$ref" to "#/\$defs/Item"))),
            )
            val created = mapOf(
                "type" to "object",
                "properties" to mapOf("items" to mapOf("type" to "array", "items" to mapOf("\$ref" to "#/\$defs/Item"))),
            )
            val added = mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "item" to mapOf(
                        "type" to "object",
                        "properties" to mapOf(
                            "productId" to mapOf("type" to "string", "x-wow-alias" to listOf("state.items.sku")),
                        ),
                    ),
                ),
            )
            val plan = aggregate(TYPE.name, "OrderState", listOf("OrderCreated", "ItemAdded"), emptyList())
            val manifest = manifest(
                listOf(plan),
                mapOf("Item" to item, "OrderState" to state, "OrderCreated" to created, "ItemAdded" to added),
            )
            val snapshot = snapshotModel(manifest, TYPE)
            snapshot.definition.aliases.assert().isEqualTo(
                mapOf(QueryField("state.items.sku") to QueryField("state.items.productId")),
            )
            val events = eventsModel(manifest, TYPE)
            events.definition.aliases.assert().isEqualTo(
                mapOf(QueryField("events.body.items.sku") to QueryField("events.body.items.productId")),
            )
        }

    @Test
    fun `a malformed alias of the other model's root is still refused by the reader`() = runTest {
        val bad = mapOf(
            "type" to "object",
            "properties" to mapOf("name" to mapOf("type" to "string", "x-wow-alias" to listOf("state.old name"))),
        )
        val empty = mapOf("type" to "object", "properties" to emptyMap<String, Any?>())
        val plan = aggregate(TYPE.name, "Empty", listOf("Changed"), emptyList())
        val manifest = manifest(listOf(plan), mapOf("Empty" to empty, "Changed" to bad))
        val failure = runCatching { eventsModel(manifest, TYPE) }.exceptionOrNull()
        failure.assert().isNotNull()
        failure!!.message.orEmpty().lowercase().assert().contains("x-wow-alias")
    }

    @Test
    fun `the build checks exactly the system fields the reader's profiles declare`() = runTest {
        val empty = mapOf("type" to "object", "properties" to emptyMap<String, Any?>())
        val plan = aggregate(TYPE.name, "State", listOf("Shipped"), listOf("region"))
        val manifest = manifest(listOf(plan), mapOf("State" to empty, "Shipped" to empty))
        val body = "${EventStreamFields.EVENTS}.${EventFields.BODY}"
        val expected = fixture("query-alias-system-fields.json")
        snapshotModel(manifest, TYPE).systemFields(SnapshotFields.STATE).assert()
            .isEqualTo(expected.getValue("shop.plan state"))
        eventsModel(manifest, TYPE).systemFields(body).assert().isEqualTo(expected.getValue("shop.plan events"))
    }

    /** The static paths of this model beside its [payload], sorted. */
    private fun QueryModelSchema.systemFields(payload: String): List<String> =
        definition.staticMatches.keys.map { it.path }.filter { it != payload && !it.startsWith("$payload.") }.sorted()

    private companion object {
        const val EVENTS = "events"
        val TYPE = AggregateType("shop", "plan")
    }
}
