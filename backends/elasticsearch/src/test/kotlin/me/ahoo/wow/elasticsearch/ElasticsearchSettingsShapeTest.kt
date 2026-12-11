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
import org.junit.jupiter.api.Test

/**
 * An index's settings compared with the ones its layout declares (#8624): declared settings must match after
 * normalizing dotted/nested keys and string values, while undeclared operator or cluster settings are ignored.
 */
class ElasticsearchSettingsShapeTest {
    private fun settings(json: String): IndexSettings = IndexSettings.of { it.withJson(json.reader()) }

    @Test
    fun `each layout's declared settings should match Elasticsearch's nested string response with extra settings`() {
        val answered = settings(
            """
            {
              "index": {
                "mapping": { "ignore_malformed": "true" },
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
        listOf(
            ElasticsearchSnapshotIndex.DEFINITION,
            ElasticsearchEventIndex.DEFINITION,
            ElasticsearchSnapshotTables.TABLE_DEFINITION,
        ).forEach { definition ->
            ElasticsearchSettingsShape.differences(definition, answered).assert().isEmpty()
        }
        // A definition with no declared settings passes even when actual settings are null.
        ElasticsearchSettingsShape.differences(ElasticsearchSnapshotTables.TABLE_DEFINITION, null).assert().isEmpty()
        ElasticsearchSettingsShape.differences("""{ "settings": { } }""", null).assert().isEmpty()
    }

    @Test
    fun `nested, dotted, unprefixed, numeric, boolean, and array settings should normalize alike`() {
        val definition = """
            {
              "settings": {
                "mapping.ignore_malformed": true,
                "index": {
                  "mapping": { "total_fields": { "limit": 2000 } }
                },
                "analysis.filter.custom": {
                  "type": "stop",
                  "stopwords": ["a,b", "1", "true"]
                },
                "index.ignored_null": null
              }
            }
        """.trimIndent()
        val matching = settings(
            """
            {
              "index": {
                "mapping": {
                  "ignore_malformed": "true",
                  "total_fields": { "limit": "2000" }
                },
                "analysis": {
                  "filter": {
                    "custom": { "type": "stop", "stopwords": ["a,b", "1", "true"] }
                  }
                }
              }
            }
            """.trimIndent(),
        )
        ElasticsearchSettingsShape.differences(definition, matching).assert().isEmpty()

        // Different array split with commas does not falsely match.
        val differentArray = settings(
            """
            {
              "index": {
                "mapping": {
                  "ignore_malformed": "true",
                  "total_fields": { "limit": "2000" }
                },
                "analysis": {
                  "filter": {
                    "custom": { "type": "stop", "stopwords": ["a", "b", "1", "true"] }
                  }
                }
              }
            }
            """.trimIndent(),
        )
        ElasticsearchSettingsShape.differences(definition, differentArray).assert().containsExactly(
            """index.analysis.filter.custom.stopwords is "["a","b","1","true"]", where this version declares "["a,b","1","true"]"""",
        )
    }

    @Test
    fun `a differing or missing declared setting should be named with its current and declared values`() {
        val wrong = settings("""{ "index": { "mapping": { "ignore_malformed": "false" } } }""")
        ElasticsearchSettingsShape.differences(ElasticsearchSnapshotIndex.DEFINITION, wrong).assert().containsExactly(
            """index.mapping.ignore_malformed is "false", where this version declares "true"""",
        )

        val missing = settings("""{ "index": { "number_of_shards": "1" } }""")
        ElasticsearchSettingsShape.differences(ElasticsearchSnapshotIndex.DEFINITION, missing).assert().containsExactly(
            """index.mapping.ignore_malformed is not set, where this version declares "true"""",
        )

        ElasticsearchSettingsShape.differences(ElasticsearchSnapshotIndex.DEFINITION, null).assert().containsExactly(
            """index.mapping.ignore_malformed is not set, where this version declares "true"""",
        )
    }

    @Test
    fun `checkSettings refusal should name the index, each difference, and the remedy`() {
        val wrong = settings("""{ "index": { "mapping": { "ignore_malformed": "false" } } }""")
        assertThrownBy<IllegalStateException> {
            ElasticsearchIndices.checkSettings("wow.s", ElasticsearchSnapshotIndex.DEFINITION, wrong)
        }.hasMessageContaining("[wow.s] has settings other than")
            .hasMessageContaining("""index.mapping.ignore_malformed is "false", where this version declares "true"""")
            .hasMessageContaining("delete [wow.s--1]")

        val matching = settings("""{ "index": { "mapping": { "ignore_malformed": "true" } } }""")
        ElasticsearchIndices.checkSettings("wow.s", ElasticsearchSnapshotIndex.DEFINITION, matching)
    }
}
