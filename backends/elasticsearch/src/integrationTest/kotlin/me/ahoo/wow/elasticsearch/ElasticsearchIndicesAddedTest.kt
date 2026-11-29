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

package me.ahoo.wow.elasticsearch

import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.StringReader

/**
 * #7370: an index an earlier version created, of the same format, lacks the `accessDeclared` mapping its layout gained
 * within it. Under `auto` the store adds it at start; under `validate` the store refuses, naming the request that adds
 * it; once added, a start adds nothing.
 */
class ElasticsearchIndicesAddedTest {
    private val context = ElasticsearchFixture.newContext()

    private class Layout(
        val kind: String,
        val format: Int,
        val definition: String,
        val mapping: TypeMapping,
        val index: String,
    )

    private fun layout(kind: String): Layout = when (kind) {
        ElasticsearchEventIndex.KIND -> Layout(
            kind,
            ElasticsearchEventIndex.FORMAT,
            ElasticsearchEventIndex.DEFINITION,
            ElasticsearchEventIndex.typeMapping(),
            ElasticsearchFixture.names.events(context, "old"),
        )
        else -> Layout(
            kind,
            ElasticsearchSnapshotIndex.FORMAT,
            ElasticsearchSnapshotIndex.DEFINITION,
            ElasticsearchSnapshotIndex.typeMapping(),
            ElasticsearchFixture.names.snapshots(context, "old"),
        )
    }

    /** The pair as the version before #7370 created it: the layout without `accessDeclared`. */
    private suspend fun createOld(layout: Layout) {
        val line = layout.definition.lines().single { it.trim().startsWith("\"accessDeclared\"") }
        val old = layout.definition.replace("\n$line", "")
        ElasticsearchFixture.client.indices().create(
            CreateIndexRequest.of {
                it.withJson(StringReader(old)).index(ElasticsearchIndices.concreteOf(layout.index))
                    .aliases(layout.index) { pair -> pair.isWriteIndex(true) }
            },
        ).await()
    }

    private suspend fun properties(layout: Layout): Set<String> =
        checkNotNull(ElasticsearchIndices(ElasticsearchFixture.client).mapping(layout.index)).properties().keys

    private suspend fun ensure(layout: Layout, ddl: Ddl): Boolean = ElasticsearchIndices(ElasticsearchFixture.client)
        .ensure(layout.index, layout.kind, layout.format, layout.definition, ddl)

    @ParameterizedTest
    @ValueSource(strings = [ElasticsearchEventIndex.KIND, ElasticsearchSnapshotIndex.KIND])
    fun `under validate an index without the mapping refuses the store, naming the request that adds it`(
        kind: String,
    ): Unit =
        runBlocking {
            val layout = layout(kind)
            createOld(layout)
            val concrete = ElasticsearchIndices.concreteOf(layout.index)
            assertThrownBy<IllegalStateException> { runBlocking { ensure(layout, Ddl.VALIDATE) } }
                .hasMessage(
                    "The Elasticsearch index [$concrete] lacks [accessDeclared], which this version maps within its " +
                        "format: start it once with ddl auto, from an account that may change mappings, or add them " +
                        "by hand: PUT /$concrete/_mapping " +
                        """{ "properties": { "accessDeclared": { "type": "object", "dynamic": true } } }""",
                )
            properties(layout).assert().doesNotContain(ElasticsearchAccessPresence.DECLARED_FIELD)
        }

    @ParameterizedTest
    @ValueSource(strings = [ElasticsearchEventIndex.KIND, ElasticsearchSnapshotIndex.KIND])
    fun `under auto an index without the mapping gains it at start, and a start after adds nothing`(
        kind: String,
    ): Unit =
        runBlocking {
            val layout = layout(kind)
            createOld(layout)
            ensure(layout, Ddl.AUTO).assert().isTrue()
            val mapping = checkNotNull(ElasticsearchIndices(ElasticsearchFixture.client).mapping(layout.index))
            mapping.properties()[ElasticsearchAccessPresence.DECLARED_FIELD]?.isObject.assert().isTrue()
            // Added: the index maps what a new one does, and validate passes now.
            properties(layout).assert().isEqualTo(layout.mapping.properties().keys)
            ensure(layout, Ddl.VALIDATE).assert().isTrue()
        }
}
