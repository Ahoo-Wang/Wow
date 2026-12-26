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

import com.fasterxml.jackson.annotation.JsonFormat
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenNode
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import java.util.EnumSet

enum class PaColor { RED, BLUE }

class PaBooleans(
    val id: String = "",
    val values: BooleanArray = booleanArrayOf(true),
    val listed: List<Boolean> = emptyList(),
)

class PaShorts(
    val id: String = "",
    val values: ShortArray = shortArrayOf(-1),
    val listed: List<Short> = emptyList(),
)

class PaLongs(
    val id: String = "",
    val values: LongArray = longArrayOf(Long.MAX_VALUE),
    val listed: List<Long> = emptyList(),
)

class PaFloats(
    val id: String = "",
    val values: FloatArray = floatArrayOf(1.5f),
    val listed: List<Float> = emptyList(),
)

class PaDoubles(
    val id: String = "",
    val values: DoubleArray = doubleArrayOf(2.5),
    val listed: List<Double> = emptyList(),
)

class PaColors(
    val id: String = "",
    val values: EnumSet<PaColor> = EnumSet.of(PaColor.BLUE),
    val listed: Set<PaColor> = emptySet(),
)

class PaNested(
    val id: String = "",
    val values: List<LongArray> = listOf(longArrayOf(1)),
    val listed: List<List<Long>> = emptyList(),
)

class PaRecolor(val values: EnumSet<PaColor> = EnumSet.of(PaColor.RED), val listed: Set<PaColor> = emptySet())

class PaRecolored(val values: DoubleArray = doubleArrayOf(0.5), val listed: List<Double> = emptyList())

class PaPlainState(val id: String = "")

class PaChars(val id: String = "", val values: CharArray = charArrayOf('a'))

class PaBinaryDoubles(
    val id: String = "",
    @JsonFormat(shape = JsonFormat.Shape.BINARY) val values: DoubleArray = doubleArrayOf(1.5),
)

/**
 * A primitive array but `char[]`, or a property declared an `EnumSet`, which Wow's JSON writes and reads as a JSON
 * array of its element, is described as one (#9837), in a state, a command and an event: its schema is that of a list
 * of its element, and each element of the array Wow's JSON writes is of the kind its items name (an enumeration's, one
 * of its values).
 */
class PrimitiveArraySchemasTest {
    /** A contract class of [role] whose `values` its `listed` describes. */
    class Row(val type: Class<*>, val role: Role) {
        override fun toString(): String = "${type.simpleName} as $role"
    }

    enum class Role { STATE, COMMAND, EVENT }

    @ParameterizedTest
    @MethodSource("rows")
    fun `the array is described as a list of its element and written as its items name`(row: Row) {
        val manifest = SchemaIntrospector(javaClass.classLoader).complete(fragmentOf(row))
        val properties = SchemaIntrospectorFixtures.defOf(manifest, row.type)["properties"] as Map<*, *>
        properties["values"].assert().isEqualTo(properties["listed"])
        // Classed as the array it is, not as a value the schema happens to describe alike.
        val model = WrittenModel.of(row.type)
        model.objectOf(model.root)!!.properties.single { it.name == "values" }.node
            .assert().isInstanceOf(WrittenNode.Array::class.java)

        val written = StateJson.mapper.valueToTree<JsonNode>(row.type.getDeclaredConstructor().newInstance())["values"]
        assertWritten(manifest, properties["values"] as Map<*, *>, written)
    }

    @ParameterizedTest
    @MethodSource("refused")
    fun `an array Wow's JSON writes as text is still refused`(type: Class<*>, cause: String) {
        val failure = assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(fragmentOf(Row(type, Role.STATE)))
        }
        failure.message.assert().contains(type.name, cause)
    }

    /** [written] is an array whose every element is of the kind [schema]'s items name, nested arrays followed. */
    private fun assertWritten(manifest: Manifest, schema: Map<*, *>, written: JsonNode) {
        schema["type"].assert().isEqualTo("array")
        written.isArray.assert().isTrue()
        written.toList().assert().isNotEmpty()
        val items = resolved(manifest, schema["items"] as Map<*, *>)
        written.forEach { element ->
            when {
                items["type"] == "array" -> assertWritten(manifest, items, element)
                items.containsKey("enum") -> (items["enum"] as List<*>).assert().contains(element.asString())
                else -> items["type"].assert().describedAs("the kind of $element").isEqualTo(kindOf(element))
            }
        }
    }

    private fun resolved(manifest: Manifest, schema: Map<*, *>): Map<*, *> =
        (schema["\$ref"] as String?)?.let { manifest.defs[Manifest.schemaKey(it)] as Map<*, *> } ?: schema

    private fun kindOf(element: JsonNode): String = when {
        element.isBoolean -> "boolean"
        element.isIntegralNumber -> "integer"
        element.isNumber -> "number"
        else -> element.nodeType.name
    }

    private fun fragmentOf(row: Row): Manifest {
        val state = if (row.role == Role.STATE) row.type else PaPlainState::class.java
        return Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "palette",
                            state = StateManifest(schemaRef(state.name)),
                            commands = listOfNotNull(
                                row.type.takeIf { row.role == Role.COMMAND }
                                    ?.let { CommandManifest("Recolor", schema = schemaRef(it.name)) },
                            ),
                            events = listOfNotNull(
                                row.type.takeIf { row.role == Role.EVENT }
                                    ?.let { EventManifest("Recolored", schema = schemaRef(it.name)) },
                            ),
                        ),
                    ),
                ),
            ),
        )
    }

    companion object {
        /** A char[], text, and a double[] its property's format writes as Base64 text, each with why it is refused. */
        @JvmStatic
        fun refused(): List<Arguments> = listOf(
            Arguments.of(PaChars::class.java, "hold it as a String"),
            Arguments.of(PaBinaryDoubles::class.java, "BinaryDoubleArraySerializer"),
        )

        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row(PaBooleans::class.java, Role.STATE),
            Row(PaShorts::class.java, Role.STATE),
            Row(PaLongs::class.java, Role.STATE),
            Row(PaFloats::class.java, Role.STATE),
            Row(PaDoubles::class.java, Role.STATE),
            Row(PaColors::class.java, Role.STATE),
            Row(PaNested::class.java, Role.STATE),
            Row(PaRecolor::class.java, Role.COMMAND),
            Row(PaRecolored::class.java, Role.EVENT),
        )
    }
}
