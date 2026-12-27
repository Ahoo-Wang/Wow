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

@file:OptIn(me.ahoo.wow.api.annotation.InternalWowApi::class)

package me.ahoo.wow.manifest.tools

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.networknt.schema.InputFormat
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.UnwrappedMembers
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import java.nio.file.Path

data class ShapedHome(val street: String, val zip: String)

/** A command that writes its home's properties as its own (`@JsonUnwrapped`), beside one of its own. */
data class MoveHome(val sku: String, @get:JsonUnwrapped(prefix = "home_") val home: ShapedHome)

/** A sealed type with a recursive subtype; its subtypes read `size` differently, so only `type` tells them apart. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes(
    JsonSubTypes.Type(ShapeTree.Leaf::class, name = "leaf"),
    JsonSubTypes.Type(ShapeTree.Node::class, name = "node"),
)
sealed interface ShapeTree {
    data class Leaf(val size: Long) : ShapeTree

    data class Node(val size: Int, val children: List<ShapeTree>) : ShapeTree
}

/** A sealed type Jackson writes as `[type id, value]`. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
sealed interface ShapePayment {
    data class Card(val amountMinor: Long) : ShapePayment

    data class Cash(val note: String) : ShapePayment
}

data class WriterShapes(
    val sku: String,
    @get:JsonUnwrapped(prefix = "home_") val home: ShapedHome,
    val tree: ShapeTree,
    val payment: ShapePayment,
)

/**
 * The shapes the writer gives a schema that a reader of the Manifest must take whole, and the keywords it can write,
 * as snapshots under `writer-shapes/` that wow-generator's tests read (#7512): `manifest.json`, a Manifest the writer
 * completed; `samples.json`, the texts Wow's JSON writes of a value of its state and of its command; `keywords.json`,
 * every keyword the writer can write, by what its value holds. Rewritten when the build asks
 * (`-Dwow-test.snapshot.update=true`).
 *
 * The shapes: a class whose `@JsonUnwrapped` member is an `allOf` part beside its own `properties` ([UnwrappedMembers]);
 * a recursive subtype, a `$ref` with its discriminator beside it ([SchemaShapes.resolve]); and a `WRAPPER_ARRAY` type,
 * arrays of `prefixItems`.
 */
class WriterShapesTest {
    private val manifest = SchemaIntrospector(javaClass.classLoader).complete(
        Manifest(
            contexts = listOf(
                ContextManifest(
                    "shapes",
                    aggregates = listOf(
                        AggregateManifest(
                            "board",
                            state = StateManifest(schemaRef(WriterShapes::class.java.name)),
                            commands = listOf(
                                CommandManifest(
                                    "MoveHome",
                                    schema = schemaRef(MoveHome::class.java.name),
                                    routes = listOf(RouteManifest("POST", "/shapes/board/{id}/move-home")),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        ),
    )

    /** [text], or the snapshot [name] rewritten from it when the build asks. */
    private fun assertSnapshot(text: String, name: String) {
        val snapshot = Path.of("src", "test", "resources", "writer-shapes", name).toFile()
        if (System.getProperty("wow-test.snapshot.update").equals("true", ignoreCase = true)) {
            snapshot.parentFile.mkdirs()
            snapshot.writeText(text)
        }
        text.assert().isEqualTo(snapshot.readText())
    }

    private fun def(type: Class<*>): Map<String, Any?> = SchemaIntrospectorFixtures.defOf(manifest, type)

    @Test
    fun `the writer's three shapes are the Manifest the generator reads`() {
        assertSnapshot(ManifestJson.pretty(ManifestTree.write(manifest)) + "\n", "manifest.json")
        // Unwrapped member's properties stand directly in the owner's properties, with no allOf part.
        val move = def(MoveHome::class.java)
        (move["properties"] as Map<*, *>).keys.assert().containsExactly("home_street", "home_zip", "sku")
        move["allOf"].assert().isNull()
        move[SchemaDialect.JSON_READER].assert().isEqualTo("unwrapped")
        // The union carries x-wow-type-id and $refs its subtypes; Node holds its type id directly with no -2 copy.
        val tree = def(ShapeTree::class.java)
        tree[SchemaDialect.TYPE_ID].assert().isEqualTo(mapOf("property" to "type"))
        val node = def(ShapeTree.Node::class.java)
        (node["properties"] as Map<*, *>).keys.assert().containsExactly("children", "size", "type")
        node["allOf"].assert().isNull()
        // Each payment subtype is a $defs definition of a prefixItems tuple, and the union carries x-wow-type-id.
        val payment = Polymorphs.property(manifest.defs, WriterShapes::class.java, "payment")
        payment[SchemaDialect.TYPE_ID].assert().isEqualTo(mapOf("wrapper" to "array"))
        Polymorphs.alternatives(manifest.defs, payment)
            .map { it["prefixItems"] as List<*> }
            .assert().allMatch { it.size == 2 }
    }

    @Test
    fun `the samples are what Wow's JSON writes, a Long past 2^53 at each depth, and validate against the definitions`() {
        val state = WriterShapes(
            sku = "s-1",
            home = ShapedHome("Main St", "100"),
            tree = ShapeTree.Node(1, listOf(ShapeTree.Leaf(9007199254740993), ShapeTree.Node(2, emptyList()))),
            payment = ShapePayment.Card(9007199254740993),
        )
        val samples = mapOf(
            "state" to StateJson.mapper.writeValueAsString(state),
            "body" to StateJson.mapper.writeValueAsString(MoveHome("s-1", ShapedHome("Main St", "100"))),
        )
        samples.getValue("state").assert().contains("9007199254740993", "\"home_street\"", "[\"ShapePayment\$Card\"")
        assertSnapshot(ManifestJson.pretty(samples) + "\n", "samples.json")

        val registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
        fun validate(defKey: String, json: String) = registry.getSchema(
            ManifestJson.pretty(
                mapOf(
                    "\$schema" to "https://json-schema.org/draft/2020-12/schema",
                    "\$ref" to schemaRef(defKey),
                    "\$defs" to manifest.defs,
                ),
            ),
            InputFormat.JSON,
        ).validate(json, InputFormat.JSON)

        validate("shapes.board", samples.getValue("state")).assert().isEmpty()
        validate("shapes.board.MoveHome", samples.getValue("body")).assert().isEmpty()
        // Negative controls: missing unwrapped field or wrong type id fails schema validation.
        validate("shapes.board.MoveHome", """{"sku":"s-1","home_street":"Main St"}""").assert().isNotEmpty()
        validate(
            "shapes.board",
            samples.getValue("state").replace("\"type\":\"node\"", "\"type\":\"unknown\""),
        ).assert().isNotEmpty()
    }

    @Test
    fun `the keywords the writer can write are Draft 2020-12 and Wow's own`() {
        val dialect = SchemaDialect.childShapes().map { (keyword, shape) ->
            val content = when (shape) {
                "one" -> SCHEMA
                "list" -> ARRAY_OF_SCHEMAS
                "named" -> NAMED_SCHEMAS
                else -> NON_SCHEMA
            }
            keyword to listOf(content)
        }
        val keywords = (DRAFT_2020_12_KEYWORDS + dialect).groupBy({ it.first }, { it.second }).mapValues { (_, holds) ->
            holds.flatten().distinct().sorted()
        }.toSortedMap()
        keywords.keys.assert().contains(
            "prefixItems",
            "allOf",
            "\$ref",
            SchemaDialect.CLASS,
            SchemaDialect.SENSITIVE,
            SchemaDialect.ENUM_DESCRIPTIONS,
        )
        assertSnapshot(ManifestJson.pretty(keywords) + "\n", "keywords.json")
    }

    private companion object {
        const val SCHEMA = "SCHEMA"
        const val ARRAY_OF_SCHEMAS = "ARRAY_OF_SCHEMAS"
        const val NAMED_SCHEMAS = "NAMED_SCHEMAS"
        const val NON_SCHEMA = "NON_SCHEMA"

        val DRAFT_2020_12_KEYWORDS: List<Pair<String, List<String>>> = listOf(
            "\$anchor" to listOf(NON_SCHEMA),
            "\$comment" to listOf(NON_SCHEMA),
            "\$defs" to listOf(NAMED_SCHEMAS),
            "\$id" to listOf(NON_SCHEMA),
            "\$ref" to listOf(NON_SCHEMA),
            "\$schema" to listOf(NON_SCHEMA),
            "additionalProperties" to listOf(SCHEMA),
            "allOf" to listOf(ARRAY_OF_SCHEMAS),
            "anyOf" to listOf(ARRAY_OF_SCHEMAS),
            "const" to listOf(NON_SCHEMA),
            "default" to listOf(NON_SCHEMA),
            "dependentRequired" to listOf(NON_SCHEMA),
            "dependentSchemas" to listOf(NAMED_SCHEMAS),
            "deprecated" to listOf(NON_SCHEMA),
            "description" to listOf(NON_SCHEMA),
            "else" to listOf(SCHEMA),
            "enum" to listOf(NON_SCHEMA),
            "examples" to listOf(NON_SCHEMA),
            "exclusiveMaximum" to listOf(NON_SCHEMA),
            "exclusiveMinimum" to listOf(NON_SCHEMA),
            "format" to listOf(NON_SCHEMA),
            "if" to listOf(SCHEMA),
            "items" to listOf(ARRAY_OF_SCHEMAS, SCHEMA),
            "maxItems" to listOf(NON_SCHEMA),
            "maxLength" to listOf(NON_SCHEMA),
            "maxProperties" to listOf(NON_SCHEMA),
            "maximum" to listOf(NON_SCHEMA),
            "minItems" to listOf(NON_SCHEMA),
            "minLength" to listOf(NON_SCHEMA),
            "minProperties" to listOf(NON_SCHEMA),
            "minimum" to listOf(NON_SCHEMA),
            "multipleOf" to listOf(NON_SCHEMA),
            "not" to listOf(SCHEMA),
            "oneOf" to listOf(ARRAY_OF_SCHEMAS),
            "pattern" to listOf(NON_SCHEMA),
            "patternProperties" to listOf(NAMED_SCHEMAS),
            "prefixItems" to listOf(ARRAY_OF_SCHEMAS),
            "properties" to listOf(NAMED_SCHEMAS),
            "propertyNames" to listOf(SCHEMA),
            "readOnly" to listOf(NON_SCHEMA),
            "required" to listOf(NON_SCHEMA),
            "then" to listOf(SCHEMA),
            "title" to listOf(NON_SCHEMA),
            "type" to listOf(NON_SCHEMA),
            "unevaluatedItems" to listOf(SCHEMA),
            "unevaluatedProperties" to listOf(SCHEMA),
            "uniqueItems" to listOf(NON_SCHEMA),
            "writeOnly" to listOf(NON_SCHEMA),
        )
    }
}
