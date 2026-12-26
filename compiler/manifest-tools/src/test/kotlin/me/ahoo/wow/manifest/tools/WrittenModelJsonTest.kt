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

import com.fasterxml.jackson.annotation.JsonInclude
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.NullNode
import tools.jackson.databind.node.ObjectNode
import java.util.Optional

/** Each inclusion that leaves a value out, beside a property written always. */
class WjIncluded(
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val maybe: String?,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY) val text: String,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY) val byName: Map<String, String>,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY) val items: List<String>,
    val always: String?,
)

/** Values not null that write a null, each under an inclusion that leaves out a null value. */
class WjNullWriting(
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val reference: Optional<String>,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val maybe: WmMaybe,
    // A reference holding a value that writes null: present, so written under NON_ABSENT and NON_EMPTY.
    @get:JsonInclude(JsonInclude.Include.NON_ABSENT) val present: Optional<WmMaybe>,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY) val filled: Optional<WmMaybe>,
    // A tree's NullNode: Jackson leaves out a null itself only.
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val tree: JsonNode,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY) val emptyTree: JsonNode,
)

/**
 * [WrittenModelJson] holds what is written to more than the names: a value its property's inclusion leaves out is a
 * problem, and so is an external type id missing beside its value. Each check passes on what the state mapper writes and
 * reports the JSON it would not write.
 */
class WrittenModelJsonTest {
    private val included = WrittenModel.of(WjIncluded::class.java)

    private fun problemsOf(model: WrittenModel, json: String): List<String> =
        WrittenModelJson(model).apply { check(StateJson.mapper.readTree(json)) }.problems

    @Test
    fun `what the state mapper writes passes, a value left out or a null written always included`() {
        listOf(
            WjIncluded(null, "", emptyMap(), emptyList(), null),
            WjIncluded("", "t", mapOf("k" to "v"), listOf("i"), "a"),
        ).forEach { instance ->
            val written = StateJson.mapper.valueToTree<JsonNode>(instance)
            WrittenModelJson(included).apply { check(written) }.problems.assert().describedAs("$written").isEmpty()
        }
    }

    @Test
    fun `a null a value writes that is not null itself passes, a reference, a tree's null or an enumeration's null value`() {
        val value = WjNullWriting(
            Optional.empty(),
            WmMaybe.NONE,
            Optional.of(WmMaybe.NONE),
            Optional.of(WmMaybe.NONE),
            NullNode.instance,
            NullNode.instance,
        )
        val written = StateJson.mapper.valueToTree<JsonNode>(value)
        written.toString().assert()
            .isEqualTo("""{"reference":null,"maybe":null,"present":null,"filled":null,"tree":null,"emptyTree":null}""")
        val model = WrittenModel.of(WjNullWriting::class.java)
        WrittenModelJson(model).apply { check(written) }.problems.assert().isEmpty()
    }

    @Test
    fun `a value its inclusion leaves out is a problem, and so is a property written always that is not there`() {
        problemsOf(included, """{"maybe":null,"always":null}""").assert()
            .containsExactly("$.maybe: null, which its inclusion NULL leaves out")
        problemsOf(included, """{"text":"","byName":{},"items":[],"always":null}""").assert().containsExactly(
            "$.text: \"\", which its inclusion EMPTY leaves out",
            "$.byName: {}, which its inclusion EMPTY leaves out",
            "$.items: [], which its inclusion EMPTY leaves out",
        )
        problemsOf(included, """{}""").assert().containsExactly("$: no key always, which the model always writes")
    }

    @Test
    fun `an external type id is written beside each value written`() {
        val model = WrittenModel.of(CsUnion::class.java)
        val written = StateJson.mapper.valueToTree<JsonNode>(
            CsUnion(
                CsByProperty("a"),
                CsByExisting("CsByExisting"),
                CsByWrapper("w"),
                CsByArray("r"),
                CsByDeduction("d"),
                CsBean("e", 1),
            ),
        ) as ObjectNode
        WrittenModelJson(model).apply { check(written) }.problems.assert().describedAs("$written").isEmpty()
        written.remove("kind")
        WrittenModelJson(model).apply { check(written) }.problems.assert()
            .containsExactly("$: no type id kind beside its value")
    }
}
