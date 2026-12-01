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
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize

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
}
