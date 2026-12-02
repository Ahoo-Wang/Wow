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

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.DatabindException

/** A Kotlin class over a Java one ([JavaTallied]) whose constructor takes the fields it inherits. */
class Tally(count: Int, name: String, val label: String) : JavaTallied() {
    init {
        this.count = count
        this.name = name
    }
}

/** A Kotlin class a Java class's creator forwards a property to ([JavaNamed]): its constructor refuses null. */
open class KotlinTitled(val name: String)

/**
 * A Kotlin class Jackson reads through a secondary constructor: it takes `size`, which the primary one defaults, and
 * not `code`, which the primary one takes with no default.
 */
class Resized(val label: String, val code: String, val size: Int = 0) {
    @JsonCreator
    constructor(label: String, size: Int) : this(label, label.uppercase(), size)
}

/** A Kotlin class that marks `required` on a property of its body, which Jackson holds for a creator's alone. */
class KotlinMarkedBody(val label: String) {
    @field:JsonProperty(required = true)
    var note: String? = null
}

/**
 * Whether a property is required, and whether it takes `null`, is Jackson's answer for the class being described, read
 * as Wow's JSON reads it (#7728): the property its creator takes, the Kotlin module's answer for a Kotlin parameter,
 * and Jackson's own for a Java one. Each row reads a body without the property through Wow's JSON ([WowJson.mapper]),
 * so what the schema says is what a read does.
 */
class CreatorRequirednessTest {
    private fun schemaOf(type: Class<*>): Map<*, *> =
        SchemaIntrospector(javaClass.classLoader).complete(QueryKeywordsTest.fragment(type)).defs
            .getValue(type.name) as Map<*, *>

    private fun Map<*, *>.required(): List<String> = (this["required"] as? List<*>).orEmpty().map { "$it" }.sorted()

    private fun Map<*, *>.type(name: String): Any? = ((this["properties"] as Map<*, *>)[name] as Map<*, *>)["type"]

    private inline fun <reified T> reads(body: String): T = WowJson.mapper.readValue(body, T::class.java)

    private inline fun <reified T> refuses(body: String) {
        assertThrows<DatabindException> { reads<T>(body) }
    }

    @Test
    fun `a Kotlin class's constructor that takes a Java field it inherits decides it`() {
        val schema = schemaOf(Tally::class.java)
        schema.required().assert().containsExactly("count", "label", "name")
        // The Kotlin parameter refuses null, so the Java reference it takes never holds it.
        schema.type("name").assert().isEqualTo("string")
        schema.type("count").assert().isEqualTo("integer")
        reads<Tally>("""{"count":1,"name":"n","label":"l"}""").name.assert().isEqualTo("n")
        refuses<Tally>("""{"count":1,"label":"l"}""")
        refuses<Tally>("""{"count":1,"name":null,"label":"l"}""")
        refuses<Tally>("""{"name":"n","label":"l"}""")
    }

    @Test
    fun `a Java creator that forwards a reference to a Kotlin constructor refuses a body without it`() {
        val schema = schemaOf(JavaNamed::class.java)
        schema.required().assert().containsExactly("name")
        schema.type("name").assert().isEqualTo("string")
        schema.type("note").assert().isEqualTo(listOf("string", "null"))
        reads<JavaNamed>("""{"name":"n"}""").note.assert().isNull()
        refuses<JavaNamed>("""{"note":"x"}""")
    }

    @Test
    fun `a Kotlin secondary constructor Jackson reads through decides, not the primary one`() {
        val schema = schemaOf(Resized::class.java)
        schema.required().assert().containsExactly("label", "size")
        reads<Resized>("""{"label":"a","size":2}""").code.assert().isEqualTo("A")
        refuses<Resized>("""{"label":"a","code":"B"}""")
    }

    @Test
    fun `required on a bean's field or setter is not held, and on a creator's parameter it is`() {
        schemaOf(JavaMarkedBean::class.java).required().assert().isEmpty()
        reads<JavaMarkedBean>("{}").code.assert().isNull()
        schemaOf(KotlinMarkedBody::class.java).required().assert().containsExactly("label")
        reads<KotlinMarkedBody>("""{"label":"l"}""").note.assert().isNull()
        // A creator's parameter is where Jackson holds it.
        schemaOf(JavaMarkedCreator::class.java).required().assert().containsExactly("code")
        reads<JavaMarkedCreator>("""{"code":"c"}""").note.assert().isNull()
        refuses<JavaMarkedCreator>("""{"note":"n"}""")
    }
}
