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

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Path

/** A tree that refers to itself through a list and a nullable reference, a sensitive value at every node. */
data class SecretTree(
    @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val secret: String,
    val children: List<SecretTree>,
    val next: SecretTree?,
)

/** Two types that refer to each other, the sensitive value in the second. */
data class MutualA(val label: String, val b: MutualB?)

data class MutualB(@field:Sensitive(SensitivityLevel.DISPLAY) val pin: String, val a: MutualA?)

/** Holds both, so each is a definition of its own rather than inlined where it is held once. */
data class MutualHolder(val a: MutualA, val b: MutualB)

/** A sealed type of a type id whose alternative holds it again. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
sealed interface SecretExpr {
    data class Lit(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val value: String) : SecretExpr

    data class Add(val left: SecretExpr, val right: SecretExpr) : SecretExpr
}

data class Formula(val expr: SecretExpr)

/** A sealed type written as an array, whose alternative holds it again: a recursion through tuple positions. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
sealed interface ArrayExpr {
    data class Leaf(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val value: String) : ArrayExpr

    data class Wrap(val inner: ArrayExpr) : ArrayExpr
}

data class ArrayFormula(val expr: ArrayExpr)

/** A recursion through a map's values. */
data class MapNode(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val code: String, val children: Map<String, MapNode>)

/** A recursion whose values hold a sensitive value outside the cycle, in a definition of its own (held twice). */
data class OwnedTree(val children: List<OwnedTree>, val owner: TreeOwner, val deputy: TreeOwner?)

data class TreeOwner(@field:Sensitive(SensitivityLevel.DISPLAY) val phone: String)

/** A recursion only through a property Jackson reads and never writes, which no read answers. */
data class InboxLoop(
    @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val secret: String,
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val previous: InboxLoop? = null,
)

/** A recursive type of nothing sensitive: the query module's fixture of a recursive state (`recursive-tree.defs.json`). */
data class PlainBranch(val label: String, val children: List<PlainBranch>, val next: PlainBranch?)

/** A sensitive value beside a recursive type of nothing sensitive, never below it. */
data class SecretBesideTree(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val secret: String, val tree: PlainBranch)

/**
 * A recursive type whose values hold a `@Sensitive` value stops the generation, in a state, an event or a command
 * (#7400): Wow masks a value by its path, and no path reaches one below a recursive reference, so a masked read and the
 * published stream answered it raw at every depth but the first. The failure names the payload, the cycle, where it
 * closes and the value, and the two ways out.
 */
class RecursiveSensitivesTest {
    private fun complete(fragment: Manifest): Manifest = SchemaIntrospector(javaClass.classLoader).complete(fragment)

    private fun refusal(state: Class<*>): String =
        assertThrows<IllegalStateException> { complete(stateFragment(state)) }.message.orEmpty()

    @Test
    fun `a type that refers to itself, through a list or a nullable reference, fails the generation`() {
        refusal(SecretTree::class.java).assert().contains(
            "Recursive types that hold a @Sensitive value",
            "shop.plan state: shop.plan -> shop.plan, closed at state.children, holding the @Sensitive value shop.plan.secret",
            "closed at state.next",
            "hold the tree flat",
            "keep the sensitive value out of the recursive type",
        )
    }

    @Test
    fun `types that refer to each other fail the generation, the cycle named`() {
        refusal(MutualHolder::class.java).assert()
            .contains(
                "shop.plan.MutualA -> shop.plan.MutualB -> shop.plan.MutualA, closed at state.a.b.a, holding the @Sensitive value shop.plan.MutualB.pin"
            )
    }

    @Test
    fun `a sealed type whose alternative holds it again fails the generation`() {
        refusal(Formula::class.java).assert().contains("shop.plan state: ", "closed at state.expr", "Lit.value")
    }

    @Test
    fun `a recursion through tuple positions or a map's values fails the generation`() {
        refusal(ArrayFormula::class.java).assert().contains("closed at state.expr", "Leaf.value")
        refusal(MapNode::class.java).assert().contains("closed at state.children", "shop.plan.code")
    }

    @Test
    fun `a sensitive value outside the cycle, which its values hold, fails the generation`() {
        refusal(OwnedTree::class.java).assert()
            .contains("closed at state.children", "holding the @Sensitive value shop.plan.TreeOwner.phone")
    }

    @Test
    fun `an event or a command that holds one fails the generation`() {
        val fragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "plan",
                            state = StateManifest(schemaRef(SecretBesideTree::class.java.name)),
                            events = listOf(EventManifest("Grown", schema = schemaRef(SecretTree::class.java.name))),
                            commands = listOf(CommandManifest("Grow", schema = schemaRef(MapNode::class.java.name))),
                        ),
                    ),
                ),
            ),
        )
        assertThrows<IllegalStateException> { complete(fragment) }.message.assert()
            .contains("shop.plan event Grown: ", "shop.plan command Grow: ")
            .doesNotContain("shop.plan state")
    }

    @Test
    fun `a recursion only through a writeOnly property, which no read answers, is generated`() {
        val loop = SchemaIntrospectorFixtures.defOf(
            // On a command, whose body carries a write-only value; a state's snapshot does not (#9143).
            complete(SchemaIntrospectorFixtures.commandFragment(InboxLoop::class.java)),
            InboxLoop::class.java
        )
        ((loop["properties"] as Map<*, *>)["previous"] as Map<*, *>)["writeOnly"].assert().isEqualTo(true)
    }

    @Test
    fun `a recursive type of nothing sensitive, beside a sensitive value, is the query module's snapshot`() {
        val completed = complete(stateFragment(SecretBesideTree::class.java))
        completed.defs.keys.assert().contains("shop.plan", "shop.plan.PlainBranch")
        val tree = complete(stateFragment(PlainBranch::class.java)).defs
        val mapper = jacksonObjectMapper()
        val snapshot = Path.of("src", "test", "resources", "query-keywords", "recursive-tree.defs.json")
        if (System.getProperty("wow-test.snapshot.update").equals("true", ignoreCase = true)) {
            snapshot.toFile().writeText(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(tree) + "\n")
        }
        tree.assert().isEqualTo(mapper.readValue(snapshot.toFile(), Map::class.java))
    }
}
