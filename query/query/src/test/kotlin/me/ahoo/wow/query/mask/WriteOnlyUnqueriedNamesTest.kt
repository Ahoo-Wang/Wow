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
import org.junit.jupiter.api.Test

/**
 * A typed map beside a property whose name no query path takes (#7746, resolved via `QueryValueSchema.unqueried` in
 * #7827): `DeclaredOnly` walks the unqueried property by its own schema instead of the map's value shape, so readable
 * values are preserved and a mismatched container does not fail the read as an undeclared write-only container.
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
                "properties" to mapOf(
                    "a b" to mapOf("\$ref" to Manifest.schemaRef("Note")),
                    "tags list" to mapOf("type" to "array", "items" to string),
                ),
                "additionalProperties" to mapOf("\$ref" to Manifest.schemaRef("Card")),
            ),
        ),
        extra = mapOf("Card" to cls("Card", "number" to pin), "Note" to cls("Note", "number" to string)),
    )

    private fun readAndWritten(stored: String): List<String> {
        val masks = PayloadMasks(manifest)
        val tree = WowJson.mapper.readTree(stored)
        val read = masks.state(ManifestFixtures.ORDER, tree.deepCopy()).toString()
        val written = checkNotNull(masks.stateMaskOf(ManifestFixtures.ORDER, revealsDisplay = false))
            .invoke(tree.deepCopy()).toString()
        return listOf(read, written)
    }

    @Test
    fun `a property no query path names beside a typed map keeps its own readable values and shape (#7746)`() {
        // Readable Note.number at "a b" is kept while Card.number on map entry "k" is removed, on both read and write.
        readAndWritten("""{"byName":{"a b":{"number":"R1"},"k":{"number":"W1"}}}""")
            .assert().containsOnly("""{"byName":{"a b":{"number":"R1"},"k":{}}}""")
        // An array at "tags list" keeps its elements instead of failing as Card's undeclared container.
        readAndWritten("""{"byName":{"tags list":["R2"],"k":{"number":"W1"}}}""")
            .assert().containsOnly("""{"byName":{"tags list":["R2"],"k":{}}}""")
        // An array stored at object-typed "a b" is pruned by Note's kind check (#7827), never failing the read.
        readAndWritten("""{"byName":{"a b":["R2"]}}""")
            .assert().containsOnly("""{"byName":{}}""")
    }
}
