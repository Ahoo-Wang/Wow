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
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import org.junit.jupiter.api.Test

/**
 * An index's mapping against the one its layout declares (#8546): every declared parameter must be the index's, read
 * through the client's model so that Elasticsearch's own spelling of a value compares as the declaration's.
 */
class ElasticsearchMappingShapeTest {
    private fun mapping(json: String): TypeMapping = TypeMapping.of { it.withJson(json.reader()) }

    @Test
    fun `each layout's mapping should compare as its own`() {
        listOf(ElasticsearchEventIndex.MAPPINGS, ElasticsearchSnapshotIndex.MAPPINGS).forEach { mappings ->
            ElasticsearchMappingShape.differences(mapping(mappings), mapping(mappings)).assert().isEmpty()
        }
    }

    @Test
    fun `Elasticsearch's spelling of a value, and what it maps beyond the declaration, should not differ`() {
        val declared = mapping(
            """{ "dynamic": false, "properties": { "access": { "type": "object", "dynamic": true } } }""",
        )
        val answered = mapping(
            """
            { "_meta": { "wow_index": "x" }, "dynamic": "false",
              "properties": { "access": { "dynamic": "true", "properties": { "role": { "type": "keyword" } } },
                              "extra": { "type": "long" } } }
            """.trimIndent(),
        )
        ElasticsearchMappingShape.differences(declared, answered).assert().isEmpty()
    }

    @Test
    fun `a property of another type, a missing one, and another root parameter should each be named by its path`() {
        val declared = mapping(
            """
            { "dynamic": false, "date_detection": false,
              "properties": { "tenant_id": { "type": "keyword" },
                              "events": { "type": "nested", "properties": { "name": { "type": "keyword" } } } } }
            """.trimIndent(),
        )
        val answered = mapping(
            """
            { "dynamic": true, "date_detection": false,
              "properties": { "tenant_id": { "type": "text" }, "events": { "type": "nested", "properties": { } } } }
            """.trimIndent(),
        )
        ElasticsearchMappingShape.differences(declared, answered).assert().containsExactlyInAnyOrder(
            "dynamic is true, where this version maps false",
            "properties.tenant_id.type is \"text\", where this version maps \"keyword\"",
            "properties.events.properties.name is not mapped, where this version maps {\"type\":\"keyword\"}",
        )
    }

    @Test
    fun `the refusal should name the index, each difference and the remedy`() {
        val definition = """{ "mappings": { "properties": { "tenant_id": { "type": "keyword" } } } }"""
        val answered = mapping("""{ "properties": { "tenant_id": { "type": "text" } } }""")
        assertThrownBy<IllegalStateException> {
            ElasticsearchIndices.checkShape("wow.s", definition, answered)
        }.hasMessageContaining("[wow.s] maps otherwise")
            .hasMessageContaining("properties.tenant_id.type is \"text\"")
            .hasMessageContaining("delete [wow.s--1]")
        ElasticsearchIndices.checkShape("wow.s", """{ "settings": { } }""", answered)
    }
}
