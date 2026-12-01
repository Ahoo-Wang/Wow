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

package me.ahoo.wow.spi.json

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.core.JsonPointer
import tools.jackson.databind.JsonNode

/**
 * A schedule's stored command ([CommandBodyJson.stored]): Wow's JSON writing of the command, pruned to the paths the
 * body writer writes. Every value of it is a value Wow's JSON wrote at its path, or the constant `null`, so it never
 * holds a write-only value, whatever the comparison sees; where the two writings do not pair, nothing is pruned by
 * guess, and the schedule is refused.
 */
class CommandBodyStoredTest {
    private fun tree(json: String): JsonNode = WowJson.mapper.readTree(json)

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `every value of the stored command is Wow's JSON's at a path the body writer writes, or a null it may hold`(
        row: BodyRow,
    ) {
        val shown = tree(WowJson.mapper.writeValueAsString(row.body))
        val written = tree(CommandBodyJson.text(row.body))

        val stored = CommandBodyJson.stored(row.body, shown)

        // Where the two writings do not pair the schedule is refused, and the tree holds Wow's JSON's value there.
        assertFromShown(JsonPointer.empty(), stored.tree, shown, written.takeIf { stored.unpaired.isEmpty() })
    }

    /**
     * Each node of [stored] below [at] is at a path [written] holds, the body writer's, when it is given; a scalar is
     * the one [shown] holds there; and a null stands where [shown] holds null or has no such path.
     */
    private fun assertFromShown(at: JsonPointer, stored: JsonNode, shown: JsonNode, written: JsonNode?) {
        written?.let { it.at(at).isMissingNode.assert().describedAs("the body writer writes $at").isFalse() }
        when {
            stored.isObject -> stored.properties().forEach { (name, value) ->
                assertFromShown(at.appendProperty(name), value, shown, written)
            }
            stored.isArray -> stored.forEachIndexed { index, item ->
                assertFromShown(at.appendIndex(index), item, shown, written)
            }
            stored.isNull -> shown.at(at).let { it.isMissingNode || it.isNull }.assert().describedAs("a null at $at")
                .isTrue()
            else -> shown.at(at).assert().describedAs("$at").isEqualTo(stored)
        }
    }

    @Test
    fun `the pruning takes no value from the body writer's writing, a write-only check left out or not`() {
        val pruned = CommandBodyJson.pruned(
            written = tree("""{"note":"n","pin":"123","lines":[{"code":"456"}]}"""),
            shown = tree("""{"note":"n","lines":[{}]}"""),
        )

        pruned.tree.toString().assert().isEqualTo("""{"note":"n","pin":null,"lines":[{"code":null}]}""")
        pruned.writeOnly.assert().containsExactly("pin", "lines[0].code")
        pruned.unpaired.assert().isEmpty()
    }

    @Test
    fun `a path only the body writer writes is the constant null, and a null there is no refusal`() {
        val pruned = CommandBodyJson.pruned(tree("""{"note":"n","pin":null}"""), tree("""{"note":"n"}"""))

        pruned.tree.toString().assert().isEqualTo("""{"note":"n","pin":null}""")
        pruned.agrees.assert().isTrue()
    }

    @Test
    fun `a property only Wow's JSON writes is pruned, and a paired scalar is Wow's JSON's`() {
        val pruned = CommandBodyJson.pruned(tree("""{"sku":"s-1"}"""), tree("""{"sku":"s-1","label":"S-1"}"""))

        pruned.tree.toString().assert().isEqualTo("""{"sku":"s-1"}""")
        pruned.agrees.assert().isTrue()
    }

    @Test
    fun `where the two writings do not pair, the path is refused and the tree holds Wow's JSON's value`() {
        val pruned = CommandBodyJson.pruned(
            written = tree(
                """{"array":{"x":1},"object":[1],"sizes":[1,2],"scalar":{"x":1},"differs":"x","same":[1]}""",
            ),
            shown = tree("""{"array":[1],"object":{"x":1},"sizes":[1],"scalar":1,"differs":"y","same":[1]}"""),
        )

        pruned.unpaired.assert().containsExactly("array", "object", "sizes", "scalar", "differs")
        pruned.writeOnly.assert().isEmpty()
        pruned.tree.toString().assert()
            .isEqualTo("""{"array":[1],"object":{"x":1},"sizes":[1],"scalar":1,"differs":"y","same":[1]}""")
    }

    companion object {
        @JvmStatic
        fun rows(): List<BodyRow> = CommandBodyValuesTest.rows() + CommandBodyAccessTest.rows() +
            CommandBodyJavaTest.rows() + CommandBodyEdgesTest.rows() + CommandBodyReadersTest.rows()
    }
}
