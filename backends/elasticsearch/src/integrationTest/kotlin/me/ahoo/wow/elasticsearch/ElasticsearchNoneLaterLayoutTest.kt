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

import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotTable
import org.junit.jupiter.api.Test
import java.io.StringReader

/**
 * A node under `ddl: none` reads a type whose snapshot index nobody made yet, which another node then makes in a layout
 * this version does not read (#10880): the node, which goes on running, refuses it at its next read.
 */
class ElasticsearchNoneLaterLayoutTest {
    private val context = ElasticsearchFixture.newContext()
    private val type = AggregateType(context, "aggregate")
    private val ref = type.ref("tenant", "a")
    private val index = ElasticsearchFixture.names.snapshots(context, type.name)

    private fun store(ddl: Ddl) =
        ElasticsearchSnapshotStore(ElasticsearchFixture.client, ElasticsearchFixture.names, context, ddl = ddl)

    private suspend fun makeIndex(format: Int) {
        val current = "\"wow_format\": ${ElasticsearchSnapshotIndex.FORMAT} }"
        ElasticsearchSnapshotIndex.DEFINITION.assert().contains(current)
        val definition = ElasticsearchSnapshotIndex.DEFINITION.replace(current, "\"wow_format\": $format }")
        ElasticsearchFixture.client.indices().create {
            it.withJson(StringReader(definition)).index(ElasticsearchIndices.concreteOf(index))
                .aliases(index) { alias -> alias.isWriteIndex(true) }
        }.await()
    }

    @Test
    fun `an index made in a later layout after a read that missed it is refused, by a load and by its table`(): Unit =
        runBlocking {
            // The tables' registry is made by a store that manages it.
            val auto = store(Ddl.AUTO)
            val other = AggregateType(context, "other")
            auto.prepare(other)
            auto.replace(other, null, SnapshotTable(1, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
            val none = store(Ddl.NONE)
            none.prepare(type)
            none.replace(type, null, SnapshotTable(1, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
            none.load(ref).assert().isNull()
            checkNotNull(none.table(type)).removed.assert().isFalse()
            makeIndex(ElasticsearchSnapshotIndex.FORMAT + 1)
            assertThrownBy<IllegalStateException> { runBlocking { none.load(ref) } }
                .message().contains(index, "records the layout snapshot/2")
            assertThrownBy<IllegalStateException> { runBlocking { none.table(type) } }
                .message().contains("records the layout snapshot/2")
        }
}
