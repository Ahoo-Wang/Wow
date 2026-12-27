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

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.moneySchema
import me.ahoo.wow.manifest.tools.SchemaIntrospectorTest.Money
import me.ahoo.wow.manifest.tools.codegen.StateViewSources
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A type argument nullable where its type is used keeps its nullability in the schema. */
class TypeArgumentsTest {
    data class Box<T>(val value: T)
    data class Pair<A, B>(val first: A, val second: B)
    enum class Status { OPEN, CLOSED }

    /** A JSON property named `$ref`, which only a schema's reference key looks like. */
    data class Link(@JsonProperty("\$ref") val target: Box<String?>)
    data class Submit(
        val nullable: Box<String?>,
        val strict: Box<String>,
        val nested: Box<Box<Int?>>,
        val listed: Box<List<String?>>,
        val boxes: List<Box<Long?>?>,
        val mixed: Pair<String?, String>,
        val status: Box<Status?>,
        val tags: Box<List<String>?>,
        val link: Link,
        val free: Map<String, Any>,
        val loose: Map<String, Any?>,
    )

    class State {
        var id: String = ""
        var box: Box<String?> = Box(null)
        var strict: Box<String> = Box("")
    }

    private val introspector = SchemaIntrospector(javaClass.classLoader, mapOf(Money::class.java.name to moneySchema))

    private val completed: Manifest = SchemaIntrospector(javaClass.classLoader).complete(
        Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "audit",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "item",
                            state = StateManifest(Manifest.schemaRef(State::class.java.name)),
                            commands = listOf(
                                CommandManifest("Submit", schema = Manifest.schemaRef(Submit::class.java.name))
                            ),
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun key(type: Class<*>, vararg arguments: String) = type.name + arguments.joinToString(",", "(", ")")

    @Suppress("UNCHECKED_CAST")
    private fun schema(key: String): Map<String, Any?> = completed.defs.getValue(key) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun property(key: String, name: String): Any? = (schema(key)["properties"] as Map<String, Any?>)[name]

    private fun ref(key: String) = mapOf("\$ref" to Manifest.schemaRef(key))

    /** [node] itself, or the definition it refers to: a type used once is written in place. */
    @Suppress("UNCHECKED_CAST")
    private fun resolved(node: Any?): Map<String, Any?> {
        val map = node as Map<String, Any?>
        return (map["\$ref"] as? String)?.let { schema(Manifest.schemaKey(it)) } ?: map
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.property(name: String): Any? = (this["properties"] as Map<String, Any?>)[name]

    @Test
    fun `a nullable argument should be a definition of its own whose members accept null`() {
        // A legal command Wow's JSON writes and reads back with its nulls.
        val command =
            Submit(
                Box(null),
                Box("s"),
                Box(Box(null)),
                Box(listOf(null)),
                listOf(null, Box(null)),
                Pair(null, "x"),
                Box(null),
                Box(null),
                Link(Box(null)),
                mapOf("any" to 1),
                mapOf("none" to null),
            )
        StateJson.mapper.readValue(
            StateJson.mapper.writeValueAsString(command),
            Submit::class.java
        ).assert().isEqualTo(command)

        val nullableBox = "audit.TypeArgumentsTest.Box(String?)"
        val strictBox = "audit.TypeArgumentsTest.Box(String)"
        property("audit.item.Submit", "nullable").assert().isEqualTo(ref(nullableBox))
        property("audit.item.Submit", "strict").assert().isEqualTo(ref(strictBox))
        property(nullableBox, "value").assert().isEqualTo(mapOf("type" to listOf("string", "null")))
        property(strictBox, "value").assert().isEqualTo(mapOf("type" to "string"))
        schema(nullableBox)["x-wow-class"].assert().isEqualTo(key(Box::class.java, "java.lang.String?"))
        schema(strictBox)["x-wow-class"].assert().isEqualTo(key(Box::class.java, "java.lang.String"))
    }

    @Test
    fun `nullability should compose through nested arguments and containers`() {
        // Box<Box<Int?>>: the inner box's argument, at depth.
        val inner = key(Box::class.java, "java.lang.Integer?")
        val nested = resolved(property("audit.item.Submit", "nested"))
        nested["x-wow-class"].assert().isEqualTo(key(Box::class.java, inner))
        resolved(nested.property("value")).property("value").assert()
            .isEqualTo(mapOf("type" to listOf("integer", "null"), "format" to "int32"))
        // Box<List<String?>>: a container inside the class keeps its items' nullability.
        val listed = key(Box::class.java, key(List::class.java, "java.lang.String?"))
        resolved(property("audit.item.Submit", "listed")).also { it["x-wow-class"].assert().isEqualTo(listed) }
            .property("value").assert()
            .isEqualTo(mapOf("type" to "array", "items" to mapOf("type" to listOf("string", "null"))))
        // List<Box<Long?>?>: a nullable item of a nullable argument.
        val longBox = key(Box::class.java, "java.lang.Long?")

        @Suppress("UNCHECKED_CAST")
        val items = (property("audit.item.Submit", "boxes") as Map<String, Any?>)["items"] as Map<String, Any?>
        val alternatives = items["anyOf"] as List<*>
        alternatives.first().assert().isEqualTo(mapOf("type" to "null"))
        resolved(alternatives.last()).also { it["x-wow-class"].assert().isEqualTo(longBox) }.property("value").assert()
            .isEqualTo(mapOf("type" to listOf("integer", "null"), "format" to "int64"))
        // Each argument on its own.
        val pair = key(Pair::class.java, "java.lang.String?", "java.lang.String")
        val mixed = resolved(property("audit.item.Submit", "mixed"))
        mixed["x-wow-class"].assert().isEqualTo(pair)
        mixed.property("first").assert().isEqualTo(mapOf("type" to listOf("string", "null")))
        mixed.property("second").assert().isEqualTo(mapOf("type" to "string"))
        // A nullable enumeration and a nullable container, written as a nullable property is.
        resolved(property("audit.item.Submit", "status")).property("value").assert().isEqualTo(
            mapOf(
                "anyOf" to listOf(
                    mapOf("type" to "null"),
                    ref("audit.TypeArgumentsTest.Status"),
                ),
            ),
        )
        schema("audit.TypeArgumentsTest.Status").assert().isEqualTo(
            mapOf(
                "type" to "string",
                "enum" to listOf("OPEN", "CLOSED"),
                "x-wow-class" to Status::class.java.name,
            ),
        )
        resolved(property("audit.item.Submit", "tags")).property("value").assert()
            .isEqualTo(mapOf("type" to listOf("array", "null"), "items" to mapOf("type" to "string")))
        // A property named `$ref` is a property, its schema's own references restored.
        resolved(resolved(property("audit.item.Submit", "link")).property("\$ref")).property("value").assert()
            .isEqualTo(mapOf("type" to listOf("string", "null")))
        // A free map: any value, null included, left unsaid.
        val free = mapOf("type" to "object", "propertyNames" to mapOf("type" to "string"))
        property("audit.item.Submit", "free").assert().isEqualTo(free)
        property("audit.item.Submit", "loose").assert().isEqualTo(free)
        completed.defs.toString().contains("Nullable").assert().isFalse()
    }

    @Test
    fun `a state view should name the nullable instantiation apart when it refuses it`() {
        val failure = assertThrows<IllegalStateException> {
            val context = completed.contexts.single()
            StateViewSources(completed.defs, mapOf(context.name to "shop.api")) { false }.of(context)
        }
        failure.message.assert().contains(key(Box::class.java, "java.lang.String?"))
    }

    data class Reading(val value: Long)

    /** Containers whose elements or values may be null, nested and not, beside ones whose may not. */
    data class ContainersState(
        val nullableItems: List<Long?>,
        val nullableValues: Map<String, String?>,
        val values: Map<String, Long>,
        val sameValues: Map<String, Long>,
        val itemsOrNull: List<Long>?,
        val nullableReadings: List<Map<String, Reading?>>,
        val reading: Reading,
        val codes: Set<String?>,
    )

    /** Arrays, as Jackson writes them: an object array's elements nullable as declared, a primitive one's never. */
    class ArraysState(val names: Array<String?>, val counts: IntArray)

    @Test
    fun `a container should be written at each use, its elements nullable as their Kotlin type arguments say`() {
        val fragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "box",
                            state = StateManifest(schemaRef(ContainersState::class.java.name)),
                        ),
                        AggregateManifest(
                            name = "shelf",
                            state = StateManifest(schemaRef(ArraysState::class.java.name)),
                        ),
                    ),
                ),
            ),
        )
        val completed = introspector.complete(fragment)
        val properties = defOf(completed, ContainersState::class.java)["properties"] as Map<*, *>
        val long = mapOf("type" to "integer", "format" to "int64")
        val nullableLong = mapOf("type" to listOf("integer", "null"), "format" to "int64")
        val byName = "propertyNames" to mapOf("type" to "string")
        properties["nullableItems"].assert().isEqualTo(mapOf("type" to "array", "items" to nullableLong))
        properties["nullableValues"].assert().isEqualTo(
            mapOf("type" to "object", "additionalProperties" to mapOf("type" to listOf("string", "null")), byName),
        )
        // A map used twice is written at each use: no definition is keyed by its erased type.
        listOf("values", "sameValues").forEach {
            properties[it].assert().isEqualTo(mapOf("type" to "object", "additionalProperties" to long, byName))
        }
        properties["itemsOrNull"].assert().isEqualTo(mapOf("type" to listOf("array", "null"), "items" to long))
        // A nullable class is a null alternative beside its reference, as on a nullable property.
        properties["nullableReadings"].assert().isEqualTo(
            mapOf(
                "type" to "array",
                "items" to mapOf(
                    "type" to "object",
                    "additionalProperties" to mapOf(
                        "anyOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to schemaRef("shop.TypeArgumentsTest.Reading"))),
                    ),
                    byName,
                ),
            ),
        )
        properties["codes"].assert().isEqualTo(
            mapOf("type" to "array", "items" to mapOf("type" to listOf("string", "null")), "uniqueItems" to true),
        )
        val arrays = defOf(completed, ArraysState::class.java)["properties"] as Map<*, *>
        arrays["names"].assert().isEqualTo(
            mapOf("type" to "array", "items" to mapOf("type" to listOf("string", "null"))),
        )
        arrays["counts"].assert().isEqualTo(
            mapOf("type" to "array", "items" to mapOf("type" to "integer", "format" to "int32")),
        )
        completed.defs.keys.assert().containsExactlyInAnyOrder(
            "shop.shelf",
            "shop.box",
            "shop.TypeArgumentsTest.Reading",
        )
    }
}
