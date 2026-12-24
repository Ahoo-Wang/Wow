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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.elasticsearch.ElasticsearchIndices.Ensured
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Index settings validated under `ddl: auto` and `ddl: validate` against a real Elasticsearch server (#8624).
 */
class ElasticsearchIndicesSettingsTest {
    private val context = ElasticsearchFixture.newContext()

    private class Layout(
        val kind: String,
        val format: Int,
        val definition: String,
        val index: String,
    )

    private fun layout(kind: String, name: String): Layout = when (kind) {
        ElasticsearchEventIndex.KIND -> Layout(
            kind,
            ElasticsearchEventIndex.FORMAT,
            ElasticsearchEventIndex.DEFINITION,
            ElasticsearchFixture.names.events(context, name),
        )
        else -> Layout(
            kind,
            ElasticsearchSnapshotIndex.FORMAT,
            ElasticsearchSnapshotIndex.DEFINITION,
            ElasticsearchFixture.names.snapshots(context, name),
        )
    }

    private suspend fun ensure(layout: Layout, ddl: Ddl): Ensured = ElasticsearchIndices(ElasticsearchFixture.client)
        .ensure(layout.index, layout.kind, layout.format, layout.definition, ddl)

    @ParameterizedTest
    @ValueSource(strings = [ElasticsearchSnapshotIndex.KIND, ElasticsearchEventIndex.KIND])
    fun `an index with a differing declared setting should be refused by validate and auto`(kind: String): Unit =
        runBlocking {
            val layout = layout(kind, "wrong_setting")
            val wrong = layout.definition.replace(
                "\"index.mapping.ignore_malformed\": true",
                "\"index.mapping.ignore_malformed\": false",
            )
            wrong.assert().isNotEqualTo(layout.definition)
            ElasticsearchFixture.client.indices().create {
                it.index(ElasticsearchIndices.concreteOf(layout.index)).withJson(wrong.reader())
                    .aliases(layout.index) { alias -> alias.isWriteIndex(true) }
            }.get()
            for (ddl in listOf(Ddl.VALIDATE, Ddl.AUTO)) {
                assertThrownBy<IllegalStateException> {
                    runBlocking { ensure(layout, ddl) }
                }.hasMessageContaining("[${layout.index}]")
                    .hasMessageContaining(
                        "index.mapping.ignore_malformed is \"false\", where this version declares \"true\"",
                    )
                    .hasMessageContaining("delete [${ElasticsearchIndices.concreteOf(layout.index)}]")
            }
        }

    @Test
    fun `an index missing a declared setting should be refused by validate and auto`(): Unit = runBlocking {
        val layout = layout(ElasticsearchSnapshotIndex.KIND, "missing_setting")
        val withoutSetting = """{ "mappings": ${ElasticsearchSnapshotIndex.MAPPINGS} }"""
        ElasticsearchFixture.client.indices().create {
            it.index(ElasticsearchIndices.concreteOf(layout.index)).withJson(withoutSetting.reader())
                .aliases(layout.index) { alias -> alias.isWriteIndex(true) }
        }.get()
        for (ddl in listOf(Ddl.VALIDATE, Ddl.AUTO)) {
            assertThrownBy<IllegalStateException> {
                runBlocking { ensure(layout, ddl) }
            }.hasMessageContaining("[${layout.index}]")
                .hasMessageContaining(
                    "index.mapping.ignore_malformed is not set, where this version declares \"true\"",
                )
                .hasMessageContaining("delete [${ElasticsearchIndices.concreteOf(layout.index)}]")
        }
    }

    @Test
    fun `an index with extra operator-added settings should pass validate and auto`(): Unit = runBlocking {
        val layout = layout(ElasticsearchSnapshotIndex.KIND, "extra_settings")
        val withExtra = layout.definition.replace(
            "\"index.mapping.ignore_malformed\": true",
            "\"index.mapping.ignore_malformed\": true, \"index.refresh_interval\": \"5s\"",
        )
        ElasticsearchFixture.client.indices().create {
            it.index(ElasticsearchIndices.concreteOf(layout.index)).withJson(withExtra.reader())
                .aliases(layout.index) { alias -> alias.isWriteIndex(true) }
        }.get()
        ensure(layout, Ddl.VALIDATE).assert().isEqualTo(Ensured.PRESENT)
        ensure(layout, Ddl.AUTO).assert().isEqualTo(Ensured.PRESENT)
    }
}
