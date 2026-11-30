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
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorageAdapter
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/**
 * The reader refuses exactly the aliases the build refuses (#7577). Each shape of `manifest-tools`'s
 * `QueryAliasShapesTest`, its `$defs` as the build writes them beside the build's verdict, is the fixture
 * `manifest/query-aliases.json` (a copy [ManifestFixturesTest] holds). Each is compiled into the query model that
 * holds it, a state's snapshot model or an aggregate's `events` model, and the model fails exactly where the build
 * failed: a shape the build lets through is one no query of the aggregate fails on, and one it refuses is one every
 * query would have failed on.
 */
class QueryAliasContractTest {
    private class Shape(val model: String, val roots: List<String>, val refused: Boolean, val defs: Map<String, Any?>)

    @Suppress("UNCHECKED_CAST")
    private val shapes: Map<String, Shape> = run {
        val text = checkNotNull(javaClass.classLoader.getResource("manifest/query-aliases.json")).readText()
        (WowJson.mapper.readValue(text, Map::class.java) as Map<String, Map<String, Any?>>).mapValues { (_, shape) ->
            Shape(
                model = shape["model"] as String,
                roots = shape["roots"] as List<String>,
                refused = shape["refused"] as Boolean,
                defs = shape["defs"] as Map<String, Any?>,
            )
        }
    }

    /** A Manifest of one aggregate holding [shape]'s roots: as its state, or as its events. */
    private fun manifest(shape: Shape): Manifest {
        val events = if (shape.model == EVENTS) {
            shape.roots.map { EventManifest(it.substringAfterLast('.'), schema = Manifest.schemaRef(it)) }
        } else {
            emptyList()
        }
        val aggregate = AggregateManifest(
            TYPE.name,
            state = StateManifest(Manifest.schemaRef(shape.roots.first())),
            events = events,
        )
        val context = ContextManifest(TYPE.context, aggregates = listOf(aggregate))
        return Manifest(contexts = listOf(context), defs = shape.defs)
    }

    /** Why the model that holds [shape] fails to compile, or null when it compiles. */
    private suspend fun failure(shape: Shape): Throwable? = runCatching {
        val manifest = manifest(shape)
        if (shape.model == EVENTS) {
            val storage = InMemoryEventQueryStorage({ emptyList() }).binding(TYPE).storage
            QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
                .compile(QuerySchemaContext(TYPE, QueryModel.EVENTS), storage).schema()
        } else {
            DefaultQueryModelSchemaProvider(
                QuerySchemaContext(TYPE, QueryModel.SNAPSHOT),
                listOf(ManifestQuerySchemaSource(manifest)),
                InMemoryQueryStorageAdapter,
            ).schema()
        }
    }.exceptionOrNull()

    @Test
    fun `the reader refuses exactly the aliases the build refuses`() = runTest {
        shapes.keys.assert().contains("two places", "a map", "two events under two names", "a writeOnly second place")
        shapes.forEach { (name, shape) ->
            val failure = failure(shape)
            (failure != null).assert().describedAs("$name: ${failure?.message}").isEqualTo(shape.refused)
            failure?.message.orEmpty().lowercase().let { message ->
                if (shape.refused) message.assert().describedAs(name).contains("alias")
            }
        }
    }

    private companion object {
        const val EVENTS = "events"
        val TYPE = AggregateType("shop", "plan")
    }
}
