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
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test

/**
 * A typed map beside a property whose name no query path takes (#7711, review point 4 at `0e48070398`): the reader
 * keeps no such name of an open object (`ManifestSchemaReader.obj` keeps it among a closed object's names alone), so
 * `DeclaredOnly` applies the map's values to it as to an entry: a readable value of the same name is removed, and a
 * stored value of another kind fails the read. No write-only value is answered. Holding the name needs a field carried
 * from the declaration through `materialize` to `QueryValueSchema`, not one condition on `DeclaredOnly`'s names, so it
 * is reported, not fixed here; the row shows what is wanted.
 */
class WriteOnlyUnqueriedNamesTest {
    private val pin = mapOf("type" to "string", "writeOnly" to true)
    private val string = mapOf("type" to "string")

    private fun cls(name: String, vararg properties: Pair<String, Any?>): Map<String, Any?> =
        mapOf("type" to "object", "x-wow-class" to "shop.$name", "properties" to mapOf(*properties))

    private val manifest = ManifestFixtures.stateManifest(
        mapOf(
            "byName" to mapOf(
                "type" to "object",
                "properties" to mapOf("a b" to mapOf("\$ref" to Manifest.schemaRef("Note"))),
                "additionalProperties" to mapOf("\$ref" to Manifest.schemaRef("Card")),
            ),
        ),
        extra = mapOf("Card" to cls("Card", "number" to pin), "Note" to cls("Note", "number" to string)),
    )

    private fun read(stored: String): String = runCatching {
        PayloadMasks(manifest).state(ManifestFixtures.ORDER, WowJson.mapper.readTree(stored)).toString()
    }.getOrElse { it.javaClass.simpleName + ": " + it.message }

    @Test
    @Disabled("#7711 review point 4: a name no query path takes is not kept beside a typed map; reported, not fixed")
    fun `a property no query path names beside a typed map keeps its own readable values`() {
        listOf(
            read("""{"byName":{"a b":{"number":"R1"},"k":{"number":"W1"}}}"""),
            read("""{"byName":{"a b":["R2"]}}"""),
        ).assert().containsExactly(
            """{"byName":{"a b":{"number":"R1"},"k":{}}}""",
            """{"byName":{"a b":["R2"]}}""",
        )
    }
}
