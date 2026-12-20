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

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonAppend
import tools.jackson.databind.annotation.JsonNaming

/** A map Jackson writes as its entries, which declares an any-getter too. */
class CountsWithMore : LinkedHashMap<String, Int>() {
    @JsonAnyGetter
    fun more(): Map<String, Int> = mapOf("more" to 1)
}

/** A state holding one. */
data class CountsHolder(val counts: CountsWithMore)

/** A class with an any-getter whose schema a module declares. */
class DeclaredExtras {
    @JsonAnyGetter
    @JsonAnySetter
    val extras: MutableMap<String, Any?> = linkedMapOf("card" to "c-1")
}

/** The same with a property. */
class DeclaredExtrasWithSku(val sku: String) {
    @JsonAnyGetter
    @JsonAnySetter
    val extras: MutableMap<String, Any?> = linkedMapOf("card" to "c-1")
}

/** A class whose any-getter is a property's getter, which a subclass inherits without overriding it. */
open class InheritedExtrasBase(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, Any?> = mapOf("card" to "c-1")

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun putExtra(key: String, value: Any?) = Unit
}

class InheritedExtras(sku: String, val note: String) : InheritedExtrasBase(sku)

/** A class whose any-getter is disabled: its map is a property as any other. */
class DisabledExtras(val sku: String) {
    @get:JsonAnyGetter(enabled = false)
    val extras: Map<String, Any?> = mapOf("card" to "c-1")
}

/** A class of no properties that a writer appends an attribute to. */
@JsonAppend(attrs = [JsonAppend.Attr(value = "appended")])
class AppendedOnly

// The shapes the compiler's QueryPropertiesJacksonTest reads too, where the mark is merged or the property renamed.

/** An interface whose function is the any-getter. */
interface JacksonSkuEntries {
    @JsonAnyGetter
    fun sku(): Map<String, Any?>
}

/** A state that implements it unmarked: Jackson takes the interface's mark, and the entries take `sku`'s place. */
class JacksonInterfaceAnyState(val id: String, val sku: String) : JacksonSkuEntries {
    override fun sku(): Map<String, Any?> = mapOf("card" to "c-1")

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

/** An annotation that bundles the any-getter's mark. */
@Target(
    AnnotationTarget.PROPERTY_GETTER,
    AnnotationTarget.FIELD,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.ANNOTATION_CLASS
)
@Retention(AnnotationRetention.RUNTIME)
@JacksonAnnotationsInside
@JsonAnyGetter
annotation class JacksonEntries

/** A bundle of that bundle. */
@Target(AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.FIELD, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@JacksonAnnotationsInside
@JacksonEntries
annotation class JacksonMoreEntries

class JacksonNestedBundleAnyState(val id: String) {
    @get:JacksonMoreEntries
    val extras: Map<String, Any?> = mapOf("card" to "c-1")

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

class JacksonBundledAnyState(val id: String) {
    @get:JacksonEntries
    val extras: Map<String, Any?> = mapOf("card" to "c-1")

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

/** A field any-getter of a renamed property: Jackson writes the property under its name, and the entries too. */
class JacksonRenamedFieldAnyState(val id: String) {
    @field:JsonAnyGetter
    @field:JsonProperty("more")
    val extras: Map<String, Any?> = mapOf("card" to "c-1")

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

/** The same renamed by the class's naming strategy. */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
class JacksonNamedFieldAnyState(val id: String) {
    @field:JsonAnyGetter
    val extraFields: Map<String, Any?> = mapOf("card" to "c-1")

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

/** A getter any-getter of a renamed property: the entries take the renamed property's place. */
class JacksonRenamedGetterAnyState(val id: String) {
    @get:JsonAnyGetter
    @get:JsonProperty("more")
    val extras: Map<String, Any?> = mapOf("card" to "c-1")

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

/**
 * The shapes of a class with an any-getter beside the rows of [OpenClassSchemasTest]: a schema that says what its
 * additional properties are keeps it, an inherited any-getter takes its place as its own does, a disabled one is no
 * any-getter, and a class of no properties Jackson writes more of is open too.
 */
class AnyGetterSchemasTest {
    private fun schemaOf(type: Class<*>, overrides: Map<String, String> = emptyMap()): Map<String, Any?> =
        defOf(SchemaIntrospector(javaClass.classLoader, overrides).complete(stateFragment(type)), type)

    /** What Wow's JSON writes of [value]: the names of its properties. */
    private fun written(value: Any): Set<String> = StateJson.mapper.writer().withAttribute("appended", "a-1")
        .writeValueAsString(value).let { StateJson.mapper.readTree(it).propertyNames().toSet() }

    private fun declared(schema: Map<*, *>): Set<String> =
        (schema["properties"] as? Map<*, *>).orEmpty().keys.map { it as String }.toSet()

    @Test
    fun `a map whose class declares an any-getter keeps the schema of its values`() {
        val counts = (schemaOf(CountsHolder::class.java)["properties"] as Map<*, *>)["counts"] as Map<*, *>
        counts["additionalProperties"].assert().isNotEqualTo(true)
        (counts["additionalProperties"] as Map<*, *>)["type"].assert().isEqualTo("integer")
    }

    @Test
    fun `a declared schema that says what its additional properties are keeps it, with properties or none`() {
        val values = """{"type": "object", "additionalProperties": {"type": "string"}}"""
        schemaOf(DeclaredExtras::class.java, mapOf(DeclaredExtras::class.java.name to values))["additionalProperties"]
            .assert().isEqualTo(mapOf("type" to "string"))
        val withSku = """{"type": "object", "properties": {"sku": {"type": "string"}}, """ +
            """"additionalProperties": {"type": "string"}}"""
        schemaOf(DeclaredExtrasWithSku::class.java, mapOf(DeclaredExtrasWithSku::class.java.name to withSku))
            .let { it["additionalProperties"] }.assert().isEqualTo(mapOf("type" to "string"))
    }

    @Test
    fun `an any-getter a class inherits without overriding it takes its property's place`() {
        val schema = schemaOf(InheritedExtras::class.java)
        val written = written(InheritedExtras("s", "n"))
        written.assert().containsExactlyInAnyOrder("sku", "note", "card")
        schema["additionalProperties"].assert().isEqualTo(true)
        declared(schema).assert().containsExactlyInAnyOrder("sku", "note")
    }

    @Test
    fun `a disabled any-getter is a property, written and declared, and the class stays closed`() {
        val schema = schemaOf(DisabledExtras::class.java)
        written(DisabledExtras("s")).assert().containsExactlyInAnyOrder("sku", "extras")
        declared(schema).assert().containsExactlyInAnyOrder("sku", "extras")
        schema.containsKey("additionalProperties").assert().isFalse()
    }

    @Test
    fun `a class of no properties a writer appends to is open`() {
        written(AppendedOnly()).assert().containsExactly("appended")
        schemaOf(AppendedOnly::class.java)["additionalProperties"].assert().isEqualTo(true)
    }

    @Test
    fun `a merged or bundled mark and a renamed property are described as Wow's JSON writes them`() {
        mapOf(
            JacksonInterfaceAnyState("i", "s") to JacksonInterfaceAnyState::class.java,
            JacksonBundledAnyState("i") to JacksonBundledAnyState::class.java,
            JacksonNestedBundleAnyState("i") to JacksonNestedBundleAnyState::class.java,
            JacksonRenamedFieldAnyState("i") to JacksonRenamedFieldAnyState::class.java,
            JacksonNamedFieldAnyState("i") to JacksonNamedFieldAnyState::class.java,
            JacksonRenamedGetterAnyState("i") to JacksonRenamedGetterAnyState::class.java,
            JavaAnyGetterOverride().apply { sku = "s" } to JavaAnyGetterOverride::class.java,
        ).forEach { (value, type) ->
            val written = written(value)
            written.assert().describedAs(type.name).contains("card")
            declared(schemaOf(type)).assert().describedAs(type.name)
                .containsExactlyInAnyOrderElementsOf(written - "card")
        }
    }
}
