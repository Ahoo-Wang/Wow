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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.elasticsearch.ElasticsearchIndices.Ensured
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * An index a store creates is its definition whole: its mapping is the definition's, `access_null` (#7425) among it,
 * and nothing is added to it at a start after (format 1 adds no property within itself: [ElasticsearchEventIndex.ADDED],
 * [ElasticsearchSnapshotIndex.ADDED]).
 */
class ElasticsearchIndicesFreshTest {
    private val context = ElasticsearchFixture.newContext()

    private class Layout(
        val kind: String,
        val format: Int,
        val definition: String,
        val mapping: TypeMapping,
        val added: Map<String, String>,
        val index: String,
    )

    private fun layout(kind: String): Layout = when (kind) {
        ElasticsearchEventIndex.KIND -> Layout(
            kind,
            ElasticsearchEventIndex.FORMAT,
            ElasticsearchEventIndex.DEFINITION,
            ElasticsearchEventIndex.typeMapping(),
            ElasticsearchEventIndex.ADDED,
            ElasticsearchFixture.names.events(context, "fresh"),
        )
        else -> Layout(
            kind,
            ElasticsearchSnapshotIndex.FORMAT,
            ElasticsearchSnapshotIndex.DEFINITION,
            ElasticsearchSnapshotIndex.typeMapping(),
            ElasticsearchSnapshotIndex.ADDED,
            ElasticsearchFixture.names.snapshots(context, "fresh"),
        )
    }

    private suspend fun properties(layout: Layout): Set<String> =
        checkNotNull(ElasticsearchIndices(ElasticsearchFixture.client).mapping(layout.index)).properties().keys

    private suspend fun ensure(layout: Layout, ddl: Ddl): Ensured = ElasticsearchIndices(ElasticsearchFixture.client)
        .ensure(layout.index, layout.kind, layout.format, layout.definition, ddl)

    @ParameterizedTest
    @ValueSource(strings = [ElasticsearchEventIndex.KIND, ElasticsearchSnapshotIndex.KIND])
    fun `a fresh index maps exactly its definition, access_null among it, and a start after adds nothing`(
        kind: String,
    ): Unit = runBlocking {
        val layout = layout(kind)
        layout.added.assert().isEmpty()
        ensure(layout, Ddl.AUTO).assert().isEqualTo(Ensured.PRESENT)
        properties(layout).assert().isEqualTo(layout.mapping.properties().keys)
            .contains(ElasticsearchAccessPresence.NULL_FIELD)
        ensure(layout, Ddl.AUTO).assert().isEqualTo(Ensured.PRESENT)
        ensure(layout, Ddl.VALIDATE).assert().isEqualTo(Ensured.PRESENT)
        properties(layout).assert().isEqualTo(layout.mapping.properties().keys)
    }
}
