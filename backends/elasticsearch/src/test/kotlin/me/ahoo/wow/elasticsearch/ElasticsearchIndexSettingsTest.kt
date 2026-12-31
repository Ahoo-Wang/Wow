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

import co.elastic.clients.elasticsearch.indices.IndexSettings
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotTables
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.JsonNode

/** The settings of an index that ignores a malformed value, or not, nested as Elasticsearch answers them. */
internal fun ignoringMalformed(value: Boolean = true): IndexSettings =
    IndexSettings.of { it.index { index -> index.mapping { mapping -> mapping.ignoreMalformed(value) } } }

/** The one setting a layout relies on, `index.mapping.ignore_malformed`, held against what an index has (#8624). */
class ElasticsearchIndexSettingsTest {
    private fun settings(json: String): IndexSettings = IndexSettings.of { it.withJson(json.reader()) }

    @ParameterizedTest
    @ValueSource(strings = [ElasticsearchEventIndex.KIND, ElasticsearchSnapshotIndex.KIND])
    fun `an index that ignores a malformed value should pass, whatever else is set`(kind: String) {
        val answered = settings(
            """
            {
              "index": {
                "mapping": { "ignore_malformed": "true", "total_fields": { "limit": "2000" } },
                "number_of_shards": "1",
                "number_of_replicas": "1",
                "refresh_interval": "5s",
                "creation_date": "1760000000000",
                "uuid": "abc",
                "version": { "created": "9050699" },
                "provided_name": "wow_snapshot__shop__order--1"
              }
            }
            """.trimIndent(),
        )
        ElasticsearchIndices.checkSettings("wow.s", kind, answered)
        ElasticsearchIndices.checkSettings("wow.s", kind, ignoringMalformed())
        // Without the `index` they are nested in, as a request may write them.
        ElasticsearchIndices.checkSettings("wow.s", kind, settings("""{ "mapping": { "ignore_malformed": true } }"""))
    }

    @ParameterizedTest
    @ValueSource(strings = [ElasticsearchEventIndex.KIND, ElasticsearchSnapshotIndex.KIND])
    fun `an index that keeps another value should be refused by both values and the remedy`(kind: String) {
        assertThrownBy<IllegalStateException> {
            ElasticsearchIndices.checkSettings("wow.s", kind, ignoringMalformed(false))
        }.hasMessage(
            "The Elasticsearch index behind [wow.s] has settings other than this version of Wow declares and relies " +
                "on: index.mapping.ignore_malformed is \"false\", where this version declares \"true\". It holds " +
                "nothing the log does not: delete [wow.s--1] and ${ElasticsearchIndices.REBUILD}; ddl auto then " +
                "creates it as declared.",
        )
    }

    @Test
    fun `an index without the setting, or without any, should be refused as not setting it`() {
        listOf(settings("""{ "index": { "number_of_shards": "1" } }"""), settings("{}"), null).forEach { held ->
            assertThrownBy<IllegalStateException> {
                ElasticsearchIndices.checkSettings("wow.s", ElasticsearchSnapshotIndex.KIND, held, "wow.s--2")
            }.hasMessageContaining("index.mapping.ignore_malformed is not set, where this version declares \"true\".")
                .hasMessageContaining("delete [wow.s--2]")
        }
    }

    @Test
    fun `the snapshot tables' index, whose definition declares no setting, should not be checked`() {
        ElasticsearchIndices.checkSettings("wow.t", ElasticsearchSnapshotTables.TABLE_KIND, null)
        ElasticsearchIndices.checkSettings("wow.t", ElasticsearchSnapshotTables.TABLE_KIND, ignoringMalformed(false))
    }

    @Test
    fun `the definitions should declare the one setting that is checked, and no other`() {
        fun declared(definition: String): JsonNode = WowJson.mapper.readTree(definition).path("settings")
        listOf(ElasticsearchSnapshotIndex.DEFINITION, ElasticsearchEventIndex.DEFINITION).forEach { definition ->
            declared(definition).assert().describedAs("Hold a setting declared beside it in checkSettings too.")
                .isEqualTo(WowJson.mapper.readTree("""{ "index.mapping.ignore_malformed": true }"""))
        }
        declared(ElasticsearchSnapshotTables.TABLE_DEFINITION).isMissingNode.assert().isTrue()
    }
}
