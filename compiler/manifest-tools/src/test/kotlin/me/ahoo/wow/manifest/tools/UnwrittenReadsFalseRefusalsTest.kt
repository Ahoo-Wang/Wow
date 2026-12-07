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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.util.Optional

/**
 * Runtime round-trip and unread proofs for each false refusal `main` gave and the model removes (the six approved
 * causes in Group 1: `@JsonIncludeProperties`, `@JsonIgnoreType` on a non-creator field, builder ignorals/inclusions,
 * a built class's own `@JsonAnySetter`, a polymorphic abstract base whose concrete leaf writes and reads the value, and
 * an abstract base read `as` / `contentAs` a concrete class that writes and reads the value). Runs on both Jackson
 * versions (`test` and `testOnSpringdocJackson`).
 */
class UnwrittenReadsFalseRefusalsTest {
    private val body: JsonMapper =
        CommandBodyJson::class.java.getDeclaredField("mapper").apply { isAccessible = true }.get(null) as JsonMapper

    private val pairs: List<Pair<JsonMapper, JsonMapper>> = listOf(
        body to WowJson.mapper,
        StateJson.mapper to StateJson.mapper,
    )

    @Test
    fun `properties excluded by @JsonIncludeProperties or @JsonIgnoreType are neither written nor read`() {
        for ((writer, reader) in pairs) {
            val excluded = ExcludedRegion().apply {
                region = "eu"
                shelf = 3
            }
            writer.writeValueAsString(excluded).assert().isEqualTo("""{"shelf":3}""")
            reader.readValue("""{"shelf":3,"region":"eu"}""", ExcludedRegion::class.java).region.assert().isEmpty()

            val excludedHidden = ExcludedHiddenRegion().apply {
                region = "eu"
                shelf = 3
            }
            writer.writeValueAsString(excludedHidden).assert().isEqualTo("""{"shelf":3}""")
            reader.readValue("""{"shelf":3,"region":"eu"}""", ExcludedHiddenRegion::class.java)
                .region.assert().isEmpty()

            writer.writeValueAsString(GtOnlyValue("v")).assert().isEqualTo("""{"value":"v"}""")
            reader.readValue("""{"value":"v","deeper":{"value":["x"]}}""", GtOnlyValue::class.java)
                .deeper.assert().isNull()

            writer.writeValueAsString(GtHoldsIgnoredType("v")).assert().isEqualTo("""{"value":"v"}""")
            reader.readValue("""{"value":"v","deeper":{"value":{"value":["x"]}}}""", GtHoldsIgnoredType::class.java)
                .deeper.assert().isNull()
        }
    }

    @Test
    fun `builder ignorals, builder inclusions, and a built class's own any-setter are unread by Jackson`() {
        for ((writer, reader) in pairs) {
            writer.writeValueAsString(UcIgnoredOnBuilder("n")).assert().isEqualTo("""{"note":"n"}""")
            reader.readValue("""{"note":"n","code":"abc"}""", UcIgnoredOnBuilder::class.java)
                .note.assert().isEqualTo("n0")

            writer.writeValueAsString(UcIncludedOnBuilder("n")).assert().isEqualTo("""{"note":"n"}""")
            reader.readValue("""{"note":"n","code":"abc"}""", UcIncludedOnBuilder::class.java)
                .note.assert().isEqualTo("n0")

            writer.writeValueAsString(UcBuiltOwnBag("n")).assert().isEqualTo("""{"note":"n"}""")
            reader.readValue("""{"note":"n","x":1}""", UcBuiltOwnBag::class.java).restSize().assert().isEqualTo(0)
        }
    }

    @Test
    fun `a polymorphic abstract base whose concrete leaf writes and reads the value round-trips losslessly`() {
        for ((writer, reader) in pairs) {
            val namedJson = writer.writeValueAsString(UrNamedLeaf("secret"))
            namedJson.assert().isEqualTo("""{"@type":"UrNamedLeaf","pin":"secret"}""")
            reader.readValue(namedJson, UrNamedParent::class.java).pin.assert().isEqualTo("secret")

            val holdsNamedJson = writer.writeValueAsString(UrHoldsNamedParent(UrNamedLeaf("secret")))
            reader.readValue(holdsNamedJson, UrHoldsNamedParent::class.java).held.pin.assert().isEqualTo("secret")

            val fieldJson = writer.writeValueAsString(UcFieldMarkedLeaf().apply { pin = "secret" })
            fieldJson.assert().isEqualTo("""{"@type":"UcFieldMarkedLeaf","pin":"secret"}""")
            reader.readValue(fieldJson, UcFieldMarked::class.java).pin.assert().isEqualTo("secret")

            val holdsFieldJson = writer.writeValueAsString(
                UcHoldsFieldMarked("s", UcFieldMarkedLeaf().apply { pin = "secret" }),
            )
            reader.readValue(holdsFieldJson, UcHoldsFieldMarked::class.java).held.pin.assert().isEqualTo("secret")
        }
    }

    @Test
    fun `an abstract base read as or contentAs a concrete class that writes and reads the value round-trips losslessly`() {
        for ((writer, reader) in pairs) {
            val readableJson = writer.writeValueAsString(UrReadableImpl("secret"))
            readableJson.assert().isEqualTo("""{"pin":"secret"}""")
            reader.readValue(readableJson, UrReadable::class.java).pin.assert().isEqualTo("secret")

            val holdsReadableJson = writer.writeValueAsString(UrHoldsReadable("s", UrReadableImpl("secret")))
            reader.readValue(holdsReadableJson, UrHoldsReadable::class.java).readable.pin.assert().isEqualTo("secret")

            val plainAsJson = writer.writeValueAsString(UrHoldsPlainAs("s", UrPlainImpl("secret")))
            reader.readValue(plainAsJson, UrHoldsPlainAs::class.java).plain.pin.assert().isEqualTo("secret")

            val contentAsJson = writer.writeValueAsString(UrContentAs("s", listOf(UrPlainImpl("secret"))))
            reader.readValue(contentAsJson, UrContentAs::class.java).items.single().pin.assert().isEqualTo("secret")

            val optionalAsJson = writer.writeValueAsString(UrOptionalContentAs("s", Optional.of(UrPlainImpl("secret"))))
            reader.readValue(optionalAsJson, UrOptionalContentAs::class.java)
                .item.orElseThrow().pin.assert().isEqualTo("secret")
        }
    }
}
