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
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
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

/** A Kotlin class that marks `required` on a parameter with a default, which the Kotlin module gives first. */
class KotlinMarkedDefault(@param:JsonProperty(required = true) val code: String = "c", val label: String)

/** A Kotlin class Jackson reads through a factory of its companion, which takes `note` with a default. */
class Coded private constructor(val code: String, val note: String) {
    companion object {
        @JvmStatic
        @JsonCreator
        fun of(code: String, note: String = "none"): Coded = Coded(code, note)
    }
}

/** A Kotlin class of no primary constructor: its properties are of its body, which Wow's JSON always writes. */
class Unconstructed {
    var code: String = "c"
    var note: String? = null

    constructor()
}

/** A value class a Kotlin constructor takes: Kotlin compiles that constructor beside a synthetic one. */
@JvmInline
value class Sku(val value: String)

/** Kotlin classes whose constructor takes a value class: with no default, with one, and nullable. */
class Stocked(val sku: Sku, val label: String)

class StockedDefault(val sku: Sku = Sku("s"), val label: String)

class StockedNullable(val sku: Sku?, val label: String)

/** A Kotlin class Jackson reads through a factory of its companion that is not `@JvmStatic`. */
class Quoted private constructor(val code: String, val note: String) {
    companion object {
        @JsonCreator
        fun of(code: String, note: String = "none"): Quoted = Quoted(code, note)
    }
}

/** A property a constructor of a superclass declares, which the subclass's constructor passes and does not take. */
open class Based(val id: String)

class Derived : Based("x")

/**
 * Whether a property is required, and whether it takes `null`, is Jackson's answer for the class being described, read
 * as Wow's JSON reads it (#7728): the property its creator takes, the Kotlin module's answer for a Kotlin parameter,
 * and Jackson's own for a Java one. Each row reads a body without the property through Wow's JSON ([WowJson.mapper]),
 * so what the schema says is what a read does.
 */
class CreatorRequirednessTest {
    private fun schemaOf(type: Class<*>): Map<*, *> =
        SchemaIntrospectorFixtures.defOf(
            SchemaIntrospector(javaClass.classLoader).complete(QueryKeywordsTest.fragment(type)),
            type,
        )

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
    fun `a Kotlin factory Jackson reads through decides, as a constructor does`() {
        schemaOf(Coded::class.java).required().assert().containsExactly("code")
        reads<Coded>("""{"code":"c"}""").note.assert().isEqualTo("none")
        refuses<Coded>("""{"note":"n"}""")
    }

    @Test
    fun `a Kotlin constructor that takes a value class is read through the function the Kotlin module maps it to`() {
        schemaOf(Stocked::class.java).required().assert().containsExactly("label", "sku")
        refuses<Stocked>("""{"label":"l"}""")
        // The default is given to a body without it.
        schemaOf(StockedDefault::class.java).required().assert().containsExactly("label")
        reads<StockedDefault>("""{"label":"l"}""").sku.assert().isEqualTo(Sku("s"))
        val nullable = schemaOf(StockedNullable::class.java)
        nullable.required().assert().containsExactly("label")
        nullable.type("sku").assert().isEqualTo(listOf("string", "null"))
        reads<StockedNullable>("""{"label":"l"}""").sku.assert().isNull()
    }

    @Test
    fun `a companion's factory that is not JvmStatic gives no default, and Wow's JSON refuses a body without it`() {
        schemaOf(Quoted::class.java).required().assert().containsExactly("code", "note")
        refuses<Quoted>("""{"code":"c"}""")
        refuses<Quoted>("""{"note":"n"}""")
    }

    @Test
    fun `a property a superclass's constructor declares and the subclass passes is not required`() {
        schemaOf(Derived::class.java).required().assert().isEmpty()
        // A body without it reads the value the subclass passes; one with it sets it; it is always written.
        reads<Derived>("{}").id.assert().isEqualTo("x")
        reads<Derived>("""{"id":"y"}""").id.assert().isEqualTo("y")
        WowJson.mapper.writeValueAsString(Derived()).assert().isEqualTo("""{"id":"x"}""")
    }

    @Test
    fun `a property no creator takes is required only as a non-null Kotlin property of a class body`() {
        // No primary constructor declares them: a body may leave them out, and Wow's JSON always writes them.
        schemaOf(Unconstructed::class.java).required().assert().containsExactly("code")
        reads<Unconstructed>("{}").code.assert().isEqualTo("c")
        // A property Jackson writes and never reads is no creator's either, a primitive included.
        schemaOf(JavaReadOnlyCreator::class.java).required().assert().containsExactly("count")
        reads<JavaReadOnlyCreator>("""{"count":1,"total":5}""").total.assert().isEqualTo(2)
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
        // Unless the Kotlin parameter has a default: the Kotlin module gives it to a body without the property.
        schemaOf(KotlinMarkedDefault::class.java).required().assert().containsExactly("label")
        reads<KotlinMarkedDefault>("""{"label":"l"}""").code.assert().isEqualTo("c")
    }
}
