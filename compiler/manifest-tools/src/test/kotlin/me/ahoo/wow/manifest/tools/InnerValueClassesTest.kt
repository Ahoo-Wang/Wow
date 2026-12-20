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

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.core.JsonParser
import tools.jackson.databind.DatabindException
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize

/** #10018's lines: each is built in an instance of this class. */
class InLines {
    inner class Line(val sku: String)

    inner class Pair(val sku: String, val qty: Int)

    data class Nested(val sku: String)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = Gift::class, name = "gift"))
    sealed interface Item

    inner class Gift(val note: String) : Item

    @JsonDeserialize(using = ReadLine::class)
    inner class Own(val sku: String)

    class ReadLine : ValueDeserializer<Own>() {
        override fun deserialize(parser: JsonParser, context: DeserializationContext): Own =
            InLines().Own(context.readTree(parser).get("sku").asString())
    }
}

data class InList(val lines: List<InLines.Line>)

data class InMap(val lines: Map<String, InLines.Pair>)

data class InDeep(val list: InList?)

data class InSealed(val item: InLines.Item)

data class InJava(val line: JavaInnerLines.Line)

data class InNested(val lines: List<InLines.Nested>, val line: JavaInnerLines.Nested)

data class InOwn(val line: InLines.Own)

/**
 * A command, an event and a state hold no inner class at any depth (#10018): Jackson writes one and builds one only inside
 * an instance of the class around it that it is reading, which the checks do not take. The refusal names the path and the cause;
 * before, it named a creator no inner class can have.
 */
class InnerValueClassesTest {
    /** A written value [of] a class that holds [inner], an inner class, at [path]. */
    class Row(val of: Any, val path: String, val inner: Class<*>) {
        override fun toString(): String = "${of.javaClass.simpleName}$path"
    }

    @ParameterizedTest
    @MethodSource("refused")
    fun `an inner class a command, an event or a state holds is refused by its path and its cause`(row: Row) {
        val type = row.of.javaClass
        val json = StateJson.mapper.writeValueAsString(row.of)
        assertThrows<DatabindException> { StateJson.mapper.readValue(json, type) }

        fragmentsOf(type).forEach { fragment ->
            val failure =
                assertThrows<IllegalStateException> { SchemaIntrospector(javaClass.classLoader).complete(fragment) }
            failure.message.assert().contains(
                "${type.name}${row.path} (${row.inner.name}): is an inner class, which Jackson builds only inside an " +
                    "instance of ${row.inner.enclosingClass.name} it is reading, and which the Manifest's checks do not take",
                "make an inner class a nested one: Kotlin's without inner, Java's static",
            )
        }
    }

    @Test
    fun `a nested class, and an inner one read by its own deserializer, are accepted`() {
        val nested = InNested(listOf(InLines.Nested("a")), JavaInnerLines.Nested().apply { sku = "b" })
        StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(nested), InNested::class.java)
            .line.sku.assert().isEqualTo("b")
        val own = InOwn(InLines().Own("a"))
        StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(own), InOwn::class.java)
            .line.sku.assert().isEqualTo("a")

        (fragmentsOf(InNested::class.java) + fragmentsOf(InOwn::class.java)).forEach { fragment ->
            SchemaIntrospector(javaClass.classLoader).complete(fragment)
        }
    }

    companion object {
        private fun fragmentsOf(type: Class<*>): List<Manifest> = listOf(
            SchemaIntrospectorFixtures.commandFragment(type),
            SchemaIntrospectorFixtures.eventFragment(type),
            SchemaIntrospectorFixtures.stateFragment(type),
        )

        @JvmStatic
        fun refused(): List<Row> {
            val lines = InLines()
            return listOf(
                Row(InList(listOf(lines.Line("a"))), ".lines[]", InLines.Line::class.java),
                Row(InMap(mapOf("k" to lines.Pair("a", 1))), ".lines{}", InLines.Pair::class.java),
                Row(InDeep(InList(listOf(lines.Line("a")))), ".list.lines[]", InLines.Line::class.java),
                Row(InSealed(lines.Gift("a")), ".item<Gift>", InLines.Gift::class.java),
                Row(InJava(JavaInnerLines().Line()), ".line", JavaInnerLines.Line::class.java),
            )
        }
    }
}
