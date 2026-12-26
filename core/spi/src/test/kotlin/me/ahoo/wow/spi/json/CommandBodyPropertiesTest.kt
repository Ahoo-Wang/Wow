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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize
import java.util.concurrent.atomic.AtomicInteger

/**
 * What a writer writes of a class, asked of the class ([CommandBodyJson.properties], #7672), is what it writes of an
 * instance of it: held over each kind of property for this writer and Wow's JSON, so the two answers cannot drift. A
 * class whose serializer cannot say its properties from the class answers none.
 */
class CommandBodyPropertiesTest {
    data class Stored(val sku: String, val quantity: Int)

    data class WriteOnly(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val sku: String, val quantity: Int)

    data class Computed(val warehouse: String, val code: String) {
        val sku: String get() = "$warehouse-$code"
    }

    data class Ignored(@get:JsonIgnore val sku: String, val quantity: Int)

    @JvmInline
    value class Code(val value: String)

    /** Written by a serializer of its own. */
    @JsonSerialize(using = OwnSerializer::class)
    data class OwnWritten(val sku: String)

    class OwnSerializer : ValueSerializer<OwnWritten>() {
        override fun serialize(value: OwnWritten, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.sku)
        }
    }

    data class AnyEntries(val sku: String) {
        @get:JsonAnyGetter
        val extra: Map<String, String> get() = mapOf("note" to "n")
    }

    data class Valued(@get:JsonValue val sku: String)

    /** Write-only properties and one written by both writers, with an inclusion of their own and without. */
    class Included(val sku: String, val quantity: Int) {
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var pin: String = ""

        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var note: String = ""

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var tags: List<String> = emptyList()
    }

    /** A class whose inclusion is its properties', but for [kept]'s own. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    class ClassIncluded(val sku: String, val code: String) {
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var pin: String = ""

        @JsonInclude(JsonInclude.Include.ALWAYS)
        var kept: String = ""
    }

    class Delegated
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(val sku: String)

    private fun names(node: tools.jackson.databind.JsonNode): Set<String> = node.propertyNames().asSequence().toSet()

    @Test
    fun `a writer's properties of a class should be what it writes of an instance, each kind of property`() {
        val values: List<Any> = listOf(
            Stored("s", 1),
            WriteOnly("s", 1),
            Computed("w", "c"),
            Ignored("s", 1),
            JavaBeanBody().apply {
                sku = "s"
                quantity = 1
            },
            JavaRecordBody("s", "n"),
        )
        values.forEach { value ->
            CommandBodyJson.properties(value.javaClass).assert().describedAs("body ${value.javaClass.simpleName}")
                .isEqualTo(names(CommandBodyJson.tree(value)))
            CommandBodyJson.properties(value.javaClass, WowJson.mapper).assert()
                .describedAs("Wow's JSON ${value.javaClass.simpleName}")
                .isEqualTo(names(WowJson.mapper.valueToTree(value)))
        }
        // The two writers differ where they should: a write-only property is the body's, a computed one Wow's JSON's.
        CommandBodyJson.properties(WriteOnly::class.java).assert().contains("sku")
        CommandBodyJson.properties(WriteOnly::class.java, WowJson.mapper).assert().doesNotContain("sku")
        CommandBodyJson.properties(Computed::class.java).assert().doesNotContain("sku")
        CommandBodyJson.properties(Computed::class.java, WowJson.mapper).assert().contains("sku")
    }

    @Test
    fun `a class whose serializer cannot say its properties from the class should answer none`() {
        listOf(Code::class.java, OwnWritten::class.java, AnyEntries::class.java, Valued::class.java).forEach { type ->
            CommandBodyJson.properties(type).assert().describedAs("body ${type.simpleName}").isNull()
            CommandBodyJson.properties(type, WowJson.mapper).assert().describedAs("Wow's JSON ${type.simpleName}")
                .isNull()
        }
        // The body writer writes a delegating creator's class whole, as Wow's JSON does: both say its properties.
        val delegated = names(CommandBodyJson.tree(Delegated("s")))
        CommandBodyJson.properties(Delegated::class.java).assert().isEqualTo(delegated)
    }

    @Test
    fun `the inclusion of each property should say whether the body leaves an empty value out`() {
        val inclusions = inclusionsOf(Included::class.java)
        inclusions.keys.assert().containsExactlyInAnyOrder("sku", "quantity", "pin", "note", "tags")
        inclusions.filterValues { it == JsonInclude.Include.NON_EMPTY }.keys.assert()
            .containsExactlyInAnyOrder("pin", "tags")
        // What it says is what the body of an instance holds, each value empty.
        names(CommandBodyJson.tree(Included("", 0))).assert().containsExactlyInAnyOrder("sku", "quantity", "note")
    }

    @Test
    fun `a class's inclusion should be each property's, one the property says otherwise of its own`() {
        val inclusions = inclusionsOf(ClassIncluded::class.java)
        inclusions["pin"].assert().isEqualTo(JsonInclude.Include.NON_EMPTY)
        inclusions["sku"].assert().isEqualTo(JsonInclude.Include.NON_EMPTY)
        inclusions["kept"].assert().isEqualTo(JsonInclude.Include.ALWAYS)
        names(CommandBodyJson.tree(ClassIncluded("", ""))).assert().containsExactly("kept")
    }

    /**
     * A final class whose own serializer cannot be made the first time a property of it asks. Jackson looks it up as it
     * resolves the holder's serializer, which it has put into its cache by then.
     */
    @JsonSerialize(using = FailsOnceSerializer::class)
    class FailsOnce(val sku: String)

    class FailsOnceSerializer : ValueSerializer<FailsOnce>() {
        override fun createContextual(ctxt: SerializationContext, property: BeanProperty?): ValueSerializer<*> {
            check(asked.incrementAndGet() > 1) { "the first lookup fails" }
            return this
        }

        override fun serialize(value: FailsOnce, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.sku)
        }

        companion object {
            /** How many times a serializer of this class was asked for the one of its place. */
            val asked = AtomicInteger()
        }
    }

    class HoldsFailsOnce(val held: FailsOnce) {
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var pin: String = ""
    }

    @Test
    fun `a class no bean serializer writes should have no inclusions`() {
        listOf(Code::class.java, OwnWritten::class.java, Valued::class.java, String::class.java).forEach { type ->
            inclusionsOf(type).assert().describedAs(type.simpleName).isEmpty()
        }
    }

    @Test
    fun `a class whose serializer failed half built should be built anew, not taken from the cache`() {
        FailsOnceSerializer.asked.set(0)
        assertThrownBy<RuntimeException> { inclusionsOf(HoldsFailsOnce::class.java) }
        FailsOnceSerializer.asked.get().assert().isEqualTo(1)

        inclusionsOf(HoldsFailsOnce::class.java)["pin"].assert().isEqualTo(JsonInclude.Include.NON_EMPTY)
        // Kept in the cache, the half-built serializer answers too, and never asks for its property's again.
        FailsOnceSerializer.asked.get().assert().isGreaterThan(1)
        names(CommandBodyJson.tree(HoldsFailsOnce(FailsOnce("s")))).assert().containsExactly("held")
    }

    private fun inclusionsOf(type: Class<*>): Map<String, JsonInclude.Include> =
        CommandBodyJson.inclusions(WowJson.mapper.constructType(type)).mapValues { it.value.valueInclusion }
}
