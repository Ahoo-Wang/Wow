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

package me.ahoo.wow.query.mask

import me.ahoo.test.asserts.assert
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

/**
 * A property whose name no query path takes (`名字`, `a.b`, `$kind`) is no field of the model, and is walked all the
 * same (#7827): the walk goes by the payload's schema, whatever a query can name. What is below such a name answers
 * only what its schema describes, for a read and a writer, revealing or not; and beside an open object's typed values,
 * such a property is held to its own schema, not to the values'.
 */
class UnqueriedNamesWalkTest {
    private val type = ManifestFixtures.ORDER

    private val masks = PayloadMasks(
        ManifestFixtures.stateManifest(
            mapOf(
                "名字" to STRING,
                "a.b" to STRING,
                "\$kind" to STRING,
                "名牌" to mapOf("type" to "object", "x-wow-class" to "shop.Tag", "properties" to mapOf("a" to STRING)),
                "scores" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("名字" to STRING),
                    "additionalProperties" to mapOf("type" to "integer"),
                ),
            ),
        ),
    )

    private fun json(text: String): JsonNode = WowJson.mapper.readTree(text)

    @Test
    fun `what is below a name no query path takes answers only what its schema describes, read and written`() {
        val stored = """{"名字":{"z":"s3cr3t"},"a.b":["s3cr3t"],"${'$'}kind":{"k":1},"名牌":{"a":"x","extra":"s3cr3t"}}"""
        listOf(false, true).forEach { reveals ->
            masks.state(type, json(stored), reveals).toString().assert().isEqualTo("""{"名牌":{"a":"x"}}""")
            checkNotNull(checkNotNull(masks.stateMaskOf(type, reveals)).written(json(stored))).toString()
                .assert().isEqualTo("""{"名牌":{"a":"x"}}""")
        }
        val described = """{"名字":"n","a.b":"d","${'$'}kind":"k","名牌":{"a":"x"}}"""
        masks.state(type, json(described)).toString().assert().isEqualTo(described)
    }

    @Test
    fun `beside an open object's typed values, such a property is held to its own schema`() {
        masks.state(type, json("""{"scores":{"名字":"张三","n":1,"o":"x"}}""")).toString()
            .assert().isEqualTo("""{"scores":{"名字":"张三","n":1}}""")
    }

    @Test
    fun `parts of an allOf that each describe such a property describe it together`() {
        val tag = mapOf(
            "type" to "object",
            "properties" to mapOf("名字" to mapOf("type" to "object", "properties" to mapOf("a" to STRING)))
        )
        val other = mapOf(
            "type" to "object",
            "properties" to mapOf("名字" to mapOf("type" to "object", "properties" to mapOf("b" to STRING)))
        )
        val masks = PayloadMasks(ManifestFixtures.stateManifest(mapOf("tag" to mapOf("allOf" to listOf(tag, other)))))
        masks.state(type, json("""{"tag":{"名字":{"a":"x","b":"y","c":"s3cr3t"}}}""")).toString()
            .assert().isEqualTo("""{"tag":{"名字":{"a":"x","b":"y"}}}""")
    }

    private companion object {
        val STRING = mapOf("type" to "string")
    }
}
