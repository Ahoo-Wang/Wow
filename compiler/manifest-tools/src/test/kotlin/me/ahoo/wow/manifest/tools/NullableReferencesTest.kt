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
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.schema.NullableReferences
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A nullable reference is written in the one spelling the guide gives, and no key names a nullable variant of a type
 * (#7293), however many nullable uses of a type the schema generator counts: what decided whether a `-nullable`
 * definition appeared.
 */
class NullableReferencesTest {
    /** Referred to only nullable, twice. */
    data class Rule(val cron: String?)

    /** An enumeration referred to only nullable, twice, from a type itself referred to only nullable. */
    enum class Level { LOW, HIGH }

    data class Sensitivity(val level: Level?, val fallback: Level?, val keep: Int)

    /** Referred to non-null once and nullable three times. */
    data class Definition(val name: String)

    /** Referred to once, nullable: written in place, as before. */
    data class Once(val x: Int)

    /** A parameterized type whose argument is nullable, its key ending in `?`, itself referred to nullable twice. */
    data class Box<T>(val value: T)

    data class Enable(
        val rule: Rule?,
        val sensitivity: Sensitivity?,
        val definition: Definition?,
        val once: Once?,
        val box: Box<String?>?,
    )

    data class Reschedule(
        @Description("When the job runs from now on.") val rule: Rule?,
        val sensitivity: Sensitivity?,
        val definition: Definition?,
        val box: Box<String?>?,
    )

    data class Define(val definition: Definition)

    class State {
        var id: String = ""
        var requested: Definition? = null
    }

    private val completed: Manifest = SchemaIntrospector(javaClass.classLoader).complete(
        Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "jobs",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "job",
                            state = StateManifest(Manifest.schemaRef(State::class.java.name)),
                            commands = listOf(Enable::class.java, Reschedule::class.java, Define::class.java).map {
                                CommandManifest(it.simpleName, schema = Manifest.schemaRef(it.name))
                            },
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun key(type: Class<*>): String = SchemaIntrospectorFixtures.keyOf(completed, type)

    private fun def(type: Class<*>): Map<String, Any?> = SchemaIntrospectorFixtures.defOf(completed, type)

    @Suppress("UNCHECKED_CAST")
    private fun property(type: Class<*>, name: String): Map<String, Any?> =
        (def(type)["properties"] as Map<String, Any?>)[name] as Map<String, Any?>

    /** The one spelling of a nullable reference to [type]'s definition. */
    private fun nullable(type: Class<*>): Map<String, Any?> =
        mapOf("anyOf" to listOf(mapOf("type" to "null"), Manifest.refSchema(key(type))))

    @Test
    fun `every key should be of the grammar, and none a nullable variant's`() {
        completed.defs.keys.filterNot(DefsKeys::isKey).assert().isEmpty()
        completed.defs.keys.assert().contains(
            "$KEY.Rule",
            "$KEY.Level",
            "$KEY.Sensitivity",
            "$KEY.Definition",
        ).doesNotContain("$KEY.Once", Once::class.java.name)
    }

    @Test
    fun `a type referred to only nullable should have its own definition, referred to by the one spelling`() {
        property(Enable::class.java, "rule").assert().isEqualTo(nullable(Rule::class.java))
        def(Rule::class.java)["type"].assert().isEqualTo("object")
        def(Rule::class.java)["properties"].assert()
            .isEqualTo(mapOf("cron" to mapOf("type" to listOf("string", "null"))))
        // An enumeration's definition is its values, the null left to each reference; held so from a type itself
        // defined from a nullable variant.
        def(Level::class.java)["enum"].assert().isEqualTo(listOf("LOW", "HIGH"))
        def(Level::class.java)["anyOf"].assert().isNull()
        listOf("level", "fallback").forEach {
            property(Sensitivity::class.java, it).assert().isEqualTo(nullable(Level::class.java))
        }
        property(Reschedule::class.java, "sensitivity").assert().isEqualTo(nullable(Sensitivity::class.java))
    }

    @Test
    fun `a parameterized type of a nullable argument referred to nullable should be its own key, never taken for a variant`() {
        // Its key ends in `?` by the grammar; the variant's key starts with what no key of the grammar starts with.
        val box = "$KEY.Box(String?)"
        completed.defs.keys.assert().contains(box)
        listOf(Enable::class.java, Reschedule::class.java).forEach {
            property(it, "box").assert()
                .isEqualTo(mapOf("anyOf" to listOf(mapOf("type" to "null"), Manifest.refSchema(box))))
        }
        (completed.defs.getValue(box) as Map<*, *>)["type"].assert().isEqualTo("object")
        DefsKeys.isKey(NullableReferences.variantName(box)).assert().isFalse()
    }

    @Test
    fun `a type referred to both ways should be referred to nullable by the one spelling`() {
        listOf(Enable::class.java, Reschedule::class.java).forEach {
            property(it, "definition").assert().isEqualTo(nullable(Definition::class.java))
        }
        property(State::class.java, "requested").assert().isEqualTo(nullable(Definition::class.java))
        property(Define::class.java, "definition").assert().isEqualTo(Manifest.refSchema("$KEY.Definition"))
        def(Definition::class.java)["type"].assert().isEqualTo("object")
    }

    @Test
    fun `a nullable reference should keep what is written beside it, and a type referred to once stay in place`() {
        property(Reschedule::class.java, "rule").assert()
            .isEqualTo(nullable(Rule::class.java) + ("description" to "When the job runs from now on."))
        val once = property(Enable::class.java, "once")
        once["type"].assert().isEqualTo(listOf("object", "null"))
        (once["properties"] as Map<*, *>).keys.assert().containsExactly("x")
    }

    @Test
    fun `a nullable variant of a shape the generator never writes should fail, naming it`() {
        // The generator makes a variant nullable by a type union or an anyOf wrapper; anything else is no variant this
        // step can take the type's own definition from, and guessing one would write another schema.
        val variant = NullableReferences.variantName("a.X")
        assertThrows<IllegalStateException> {
            NullableReferences.respelled(mapOf(variant to mapOf("type" to "object")))
        }.message.assert().startsWith("The schema generator wrote the nullable variant $variant in a shape")
        // No variant: the definitions are themselves.
        val plain = mapOf("a.X" to mapOf<String, Any?>("type" to "object"))
        NullableReferences.respelled(plain).assert().isSameAs(plain)
    }

    @Test
    fun `a variant should give its type's definition from either nullable shape, and no other`() {
        val variant = NullableReferences.variantName("a.X")
        val reference = mapOf("\$ref" to Manifest.schemaRef(variant), "title" to "X")
        // A union of several types loses only its null.
        NullableReferences.respelled(
            mapOf(variant to mapOf("type" to listOf("string", "integer", "null")), "a.Y" to reference),
        ).assert().isEqualTo(
            mapOf(
                "a.X" to mapOf("type" to listOf("string", "integer")),
                "a.Y" to mapOf(
                    "anyOf" to listOf(mapOf("type" to "null"), Manifest.refSchema("a.X")),
                    "title" to "X",
                ),
            ),
        )
        // A reference that points elsewhere than into `$defs` is not a variant's.
        val elsewhere = mapOf("a.Z" to mapOf("\$ref" to "#"), variant to mapOf("type" to listOf("object", "null")))
        NullableReferences.respelled(elsewhere).getValue("a.Z").assert().isEqualTo(mapOf("\$ref" to "#"))
        listOf(
            mapOf("type" to listOf("object")),
            mapOf("anyOf" to listOf(mapOf("type" to "null"), mapOf("type" to "object")), "title" to "X"),
            mapOf("anyOf" to listOf(mapOf("type" to "null"))),
            mapOf("anyOf" to listOf(mapOf("type" to "object"), mapOf("type" to "null"))),
        ).forEach { shape ->
            assertThrows<IllegalStateException> { NullableReferences.respelled(mapOf(variant to shape)) }
                .message.assert().describedAs(shape.toString()).contains("in a shape this introspector does not know")
        }
    }

    private companion object {
        /** What precedes a class of this file in its key. */
        const val KEY = "jobs.NullableReferencesTest"
    }
}
