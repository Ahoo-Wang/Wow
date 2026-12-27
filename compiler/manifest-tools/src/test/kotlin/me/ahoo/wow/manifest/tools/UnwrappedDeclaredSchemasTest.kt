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

import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The schema a module declares (`schemaOverrides`) of an unwrapped member's class is written into the member's holder
 * as the flat object it says, through what it refers to and joins (#10484); one that is no flat object stops the build,
 * naming the member, where its properties would have been left out without a word.
 */
class UnwrappedDeclaredSchemasTest {
    data class Place(val city: String, val zip: String)

    data class Zipped(val zip: String)

    data class Home(val city: String, val zip: String)

    data class Moved(val id: String, @get:JsonUnwrapped(prefix = "home_") val home: Home)

    /** The schema of [Moved], its `home` class declared as [declared], beside [others]. */
    private fun moved(declared: String, vararg others: Pair<Class<*>, String>): Map<String, Any?> {
        val overrides = others.associate { (type, schema) -> type.name to schema } +
            (Home::class.java.name to declared)
        val completed = SchemaIntrospector(javaClass.classLoader, overrides).complete(stateFragment(Moved::class.java))
        return defOf(completed, Moved::class.java)
    }

    private fun refusal(declared: String, vararg others: Pair<Class<*>, String>): String =
        assertThrows<IllegalStateException> { moved(declared, *others) }.message.orEmpty()

    private fun assertFlat(schema: Map<String, Any?>, city: Map<String, Any?> = STRING) {
        schema["properties"].assert().isEqualTo(mapOf("home_city" to city, "home_zip" to STRING, "id" to STRING))
        schema["required"].assert().isEqualTo(listOf("home_city", "home_zip", "id"))
        listOf("\$ref", "allOf").forEach { schema.containsKey(it).assert().describedAs(it).isFalse() }
    }

    @Test
    fun `a reference to a class gives the holder that class's properties, generated or declared`() {
        assertFlat(moved(ref(Place::class.java)))
        assertFlat(moved(ref(Place::class.java), Place::class.java to CITY_AND_ZIP))
    }

    @Test
    fun `an allOf gives the holder the properties and the required names of each part`() {
        assertFlat(moved("""{"allOf":[${part("city")},${ref(Zipped::class.java)}]}"""))
        // Beside properties of its own, at any depth.
        assertFlat(
            moved(
                """{"type":"object","properties":{"city":{"type":"string"}},"required":["city"],""" +
                    """"allOf":[{"allOf":[${part("zip")}]}]}""",
            ),
        )
        // A property two parts declare holds as both; one they declare alike is one.
        assertFlat(
            moved(
                """{"allOf":[$CITY_AND_ZIP,${part("zip")},""" +
                    """{"type":"object","properties":{"city":{"minLength":1}}}]}""",
            ),
            city = STRING + ("minLength" to 1),
        )
    }

    @Test
    fun `a schema that tells the object by alternatives is refused, naming the member and the declaration`() {
        listOf("anyOf", "oneOf").forEach { keyword ->
            refusal("""{"$keyword":[${part("city")},${part("zip")}]}""").assert().describedAs(keyword).contains(
                "Unwrapped member ${Moved::class.java.name}#home",
                "schemaOverrides declares of ${Home::class.java.name}",
                "tells its object by \"$keyword\"",
                "an unwrapped class needs a flat object schema",
            )
        }
        // Within a part too, which would be left out alike.
        refusal("""{"allOf":[${part("city")},{"anyOf":[${part("zip")}]}]}""").assert()
            .contains("tells its object by \"anyOf\"")
    }

    @Test
    fun `a reference to no class, or one that comes back to where it began, is refused`() {
        refusal("""{"${'$'}ref":"#/${'$'}defs/com.example.Missing"}""").assert().contains(
            "refers to #/\$defs/com.example.Missing, which is no class of the build",
            "an unwrapped class needs a flat object schema",
        )
        refusal(ref(Place::class.java), Place::class.java to ref(Home::class.java)).assert().contains(
            "refers to itself (${Home::class.java.name} -> ${Place::class.java.name} -> ${Home::class.java.name})",
        )
    }

    private companion object {
        val STRING = mapOf("type" to "string")

        const val CITY_AND_ZIP = """{"type":"object","properties":""" +
            """{"city":{"type":"string"},"zip":{"type":"string"}},"required":["city","zip"]}"""

        /** An object of the one required property [name]. */
        fun part(name: String) = """{"type":"object","properties":{"$name":{"type":"string"}},"required":["$name"]}"""

        fun ref(type: Class<*>) = """{"${'$'}ref":"#/${'$'}defs/${type.name}"}"""
    }
}
