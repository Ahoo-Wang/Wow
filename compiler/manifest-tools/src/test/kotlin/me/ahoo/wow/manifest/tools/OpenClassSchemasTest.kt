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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.annotation.JsonAppend

/** A state whose any-getter method writes its extras beside its properties. */
class ExtrasByMethod(val sku: String) {
    private val extras = linkedMapOf<String, Any?>("card" to "c-1")

    @JsonAnyGetter
    fun extras(): Map<String, Any?> = extras

    @JsonAnySetter
    fun put(name: String, value: Any?) {
        extras[name] = value
    }
}

/** A state whose any-getter is a property's getter. */
class ExtrasByProperty(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, Int> = mapOf("count" to 1)

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(name: String, value: Any?) = Unit
}

/** A state whose any-getter and any-setter are a property's field, as Kotlin puts the marks with no use-site. */
class ExtrasByField(val sku: String) {
    @JsonAnyGetter
    @JsonAnySetter
    val extras: MutableMap<String, Any?> = linkedMapOf("card" to "c-1")
}

/** The same, with the field named as the use-site. */
class ExtrasByFieldSite(val sku: String) {
    @field:JsonAnyGetter
    @field:JsonAnySetter
    val extras: MutableMap<String, Any?> = linkedMapOf("card" to "c-1")
}

/** A state whose any-getter is a property's getter and its any-setter the property's field. */
class ExtrasByGetterAndField(val sku: String) {
    @get:JsonAnyGetter
    @JsonAnySetter
    val extras: MutableMap<String, Any?> = linkedMapOf("card" to "c-1")
}

/** A state whose only property is its any-getter's. */
class ExtrasAlone {
    @JsonAnyGetter
    @JsonAnySetter
    val extras: MutableMap<String, Any?> = linkedMapOf("card" to "c-1")
}

/**
 * A state whose any-getter method is named as another property: Jackson writes its entries in that property's place,
 * and not the property.
 */
class ExtrasNamedAsProperty(val sku: String, val note: String) {
    @JsonAnyGetter
    fun sku(): Map<String, Any?> = mapOf("card" to "c-1")

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(name: String, value: Any?) = Unit
}

/** A state a writer appends an attribute to. */
@JsonAppend(attrs = [JsonAppend.Attr(value = "appended")])
data class Appended(val sku: String)

data class Address(val city: String, val zip: String)

/** A state that writes its address's properties as its own. */
data class Unwrapped(val sku: String, @get:JsonUnwrapped val address: Address)

/** A state Jackson writes as its properties alone. */
data class Plain(val sku: String)

/** A sealed type of a type id and no `@JsonSubTypes`: Wow's JSON finds its subclasses, an `object` among them (#7299). */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
sealed interface ReviewShape {
    data class Circle(val radius: Int) : ReviewShape

    data class Square(val side: Int, val label: String) : ReviewShape

    data object Dot : ReviewShape
}

/** A state that holds one. */
data class Drawing(val main: ReviewShape)

/**
 * A class Jackson writes more of than its properties (`@JsonAnyGetter`, `@JsonAppend`) is described as open
 * (`additionalProperties: true`): Wow reads a class's schema without it as closed, which a masked read answers only
 * the declared properties of. A class Jackson writes as its properties alone keeps its closed schema, `@JsonUnwrapped`
 * included, whose nested properties the schema already declares.
 */
class OpenClassSchemasTest {
    private fun schemaOf(type: Class<*>): Map<String, Any?> =
        defOf(SchemaIntrospector(javaClass.classLoader).complete(stateFragment(type)), type)

    /** What Wow's JSON writes of [value]: the names of its properties. */
    private fun written(value: Any): Set<String> = StateJson.mapper.writer().withAttribute("appended", "a-1")
        .writeValueAsString(value).let { StateJson.mapper.readTree(it).propertyNames().toSet() }

    /**
     * The schema of [type] held to what Wow's JSON writes of [value]: open, and declaring each name it writes but the
     * [entries] of its any-getter, and no other.
     */
    private fun heldToWriter(type: Class<*>, value: Any, entries: Set<String>) {
        val schema = schemaOf(type)
        val written = written(value)
        written.assert().describedAs(type.name).containsAll(entries)
        schema["additionalProperties"].assert().describedAs(type.name).isEqualTo(true)
        declared(schema).assert().describedAs(type.name).containsExactlyInAnyOrderElementsOf(written - entries)
    }

    /** The names [schema] declares: its properties' and those of each `allOf` part. */
    private fun declared(schema: Map<*, *>): Set<String> =
        (schema["properties"] as? Map<*, *>).orEmpty().keys.map { it as String }.toSet() +
            (schema["allOf"] as? List<*>).orEmpty().flatMap { declared(it as Map<*, *>) }

    @Test
    fun `a class with an any-getter method is open, and its properties are kept`() {
        val schema = schemaOf(ExtrasByMethod::class.java)
        written(ExtrasByMethod("s")).assert().containsExactly("sku", "card")
        schema["additionalProperties"].assert().isEqualTo(true)
        declared(schema).assert().containsExactly("sku")
        schema["x-wow-class"].assert().isEqualTo(ExtrasByMethod::class.java.name)
    }

    @Test
    fun `a class whose any-getter is a property's getter is open`() {
        val schema = schemaOf(ExtrasByProperty::class.java)
        written(ExtrasByProperty("s")).assert().containsExactly("sku", "count")
        schema["additionalProperties"].assert().isEqualTo(true)
        // The property whose getter is the any-getter is no property: Jackson writes its entries in its place.
        declared(schema).assert().containsExactly("sku")
    }

    @Test
    fun `a class whose any-getter is a field is open, and the field is no property`() {
        val schema = schemaOf(JavaExtrasByField::class.java)
        written(JavaExtrasByField().apply { sku = "s" }).assert().containsExactlyInAnyOrder("sku", "card")
        schema["additionalProperties"].assert().isEqualTo(true)
        declared(schema).assert().containsExactly("sku")
    }

    @Test
    fun `a Kotlin property whose field or getter is the any-getter is no property`() {
        heldToWriter(ExtrasByField::class.java, ExtrasByField("s"), setOf("card"))
        heldToWriter(ExtrasByFieldSite::class.java, ExtrasByFieldSite("s"), setOf("card"))
        heldToWriter(ExtrasByGetterAndField::class.java, ExtrasByGetterAndField("s"), setOf("card"))
    }

    @Test
    fun `a class whose only property is its any-getter's declares none and stays open`() {
        heldToWriter(ExtrasAlone::class.java, ExtrasAlone(), setOf("card"))
    }

    @Test
    fun `a Java field whose getter is the any-getter is no property, its own class's or a superclass's`() {
        heldToWriter(JavaExtrasByGetter::class.java, JavaExtrasByGetter().apply { sku = "s" }, setOf("card"))
        heldToWriter(JavaExtrasInherited::class.java, JavaExtrasInherited().apply { sku = "s" }, setOf("card"))
        // The superclass, which has no any-getter, writes and declares its extras.
        val base = schemaOf(JavaExtrasBase::class.java)
        declared(base).assert().containsExactlyInAnyOrderElementsOf(written(JavaExtrasBase().apply { sku = "s" }))
        base.containsKey("additionalProperties").assert().isFalse()
    }

    @Test
    fun `an any-getter named as another property takes that property's place, as Wow's JSON writes it`() {
        heldToWriter(ExtrasNamedAsProperty::class.java, ExtrasNamedAsProperty("s", "n"), setOf("card"))
    }

    @Test
    fun `a class with JsonAppend is open`() {
        val schema = schemaOf(Appended::class.java)
        written(Appended("s")).assert().containsExactly("sku", "appended")
        schema["additionalProperties"].assert().isEqualTo(true)
        declared(schema).assert().containsExactly("sku")
    }

    @Test
    fun `an unwrapped property's properties are declared, and the class stays closed`() {
        val schema = schemaOf(Unwrapped::class.java)
        val written = written(Unwrapped("s", Address("c", "z")))
        written.assert().containsExactlyInAnyOrder("sku", "city", "zip")
        declared(schema).assert().containsExactlyInAnyOrderElementsOf(written)
        schema.containsKey("additionalProperties").assert().isFalse()
    }

    @Test
    fun `a class Jackson writes as its properties alone stays closed`() {
        val schema = schemaOf(Plain::class.java)
        declared(schema).assert().containsExactlyInAnyOrderElementsOf(written(Plain("s")))
        schema.containsKey("additionalProperties").assert().isFalse()
        // Nor is a map or a nested class opened.
        schemaOf(Address::class.java).containsKey("additionalProperties").assert().isFalse()
    }

    @Test
    fun `a sealed type of a type id and no listed subtypes declares what Wow's JSON writes of each subclass`() {
        // Described as its base alone, it declared only `kind`, and a masked read pruned every subclass's property.
        val defs = SchemaIntrospector(javaClass.classLoader).complete(stateFragment(Drawing::class.java)).defs
        val main = Polymorphs.property(defs, Drawing::class.java, "main")
        val alternatives = Polymorphs.alternatives(defs, main)
        val values = listOf(ReviewShape.Circle(7), ReviewShape.Square(3, "s"), ReviewShape.Dot)
        val kinds = values.map { StateJson.mapper.readTree(StateJson.mapper.writeValueAsString(it as ReviewShape)) }
        alternatives.map { Polymorphs.constOf(it, "kind") }.assert()
            .containsExactlyInAnyOrderElementsOf(kinds.map { it["kind"].asString() })
        kinds.forEach { tree ->
            val alternative = alternatives.single { Polymorphs.constOf(it, "kind") == tree["kind"].asString() }
            declared(alternative).assert().describedAs(tree.toString()).containsAll(tree.propertyNames().toSet())
        }
    }
}
