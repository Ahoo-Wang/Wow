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

package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/** What an object's properties are, read through each way `$defs` spells them. */
class SchemaPropertiesTest {
    private val status = mapOf(
        "type" to "string",
        "enum" to listOf("OPEN", "CLOSED"),
        "description" to "How it stands."
    )
    private val defs = mapOf(
        "Status" to status,
        "Alias" to Manifest.refSchema("Status"),
        "Secret" to mapOf("type" to "string", "writeOnly" to true),
        "Address" to objectOf("city" to STRING),
        "Loop" to Manifest.refSchema("Loop"),
        "Payment" to mapOf("anyOf" to listOf(objectOf("card" to STRING), objectOf("cash" to STRING))),
    )

    private fun of(schema: Map<String, Any?>) = SchemaProperties.of(schema, defs)

    private fun property(schema: Any?): SchemaProperty = checkNotNull(of(objectOf("it" to schema))).single()

    @Test
    fun `a property should be read through its reference, its parts and its one alternative`() {
        val spellings = listOf(
            status,
            Manifest.refSchema("Status"),
            Manifest.refSchema("Alias"),
            mapOf("allOf" to listOf(Manifest.refSchema("Status"))),
            mapOf("anyOf" to listOf(Manifest.refSchema("Status"))),
            mapOf("oneOf" to listOf(Manifest.refSchema("Alias"))),
        )
        spellings.forEach { spelling ->
            property(spelling).run {
                scalar.assert().describedAs("$spelling").isEqualTo("string")
                nullable.assert().describedAs("$spelling").isFalse()
                values.assert().describedAs("$spelling").isEqualTo(listOf("OPEN", "CLOSED"))
                this["description"].assert().describedAs("$spelling").isEqualTo("How it stands.")
            }
        }
    }

    @Test
    fun `a null among the types or the alternatives should make a property nullable`() {
        listOf(
            mapOf("type" to listOf("string", "null")),
            Manifest.nullableSchema(Manifest.refSchema("Status")),
            mapOf("oneOf" to listOf(Manifest.refSchema("Status"), mapOf("type" to "null"))),
            mapOf("enum" to listOf("OPEN", null)),
        ).forEach { spelling ->
            property(spelling).run {
                scalar.assert().describedAs("$spelling").isEqualTo("string")
                nullable.assert().describedAs("$spelling").isTrue()
            }
        }
    }

    @Test
    fun `what is written beside a reference should come before what the definition says`() {
        val money = mapOf("currency" to "CNY")
        val told = property(Manifest.refSchema("Status") + ("description" to "Now.") + ("x-wow-money" to money))
        told["description"].assert().isEqualTo("Now.")
        told["format"].assert().isNull()
        told.saying("x-wow-decimal", "x-wow-money")?.get("x-wow-money").assert().isEqualTo(money)
        told.saying("x-wow-decimal").assert().isNull()
    }

    @Test
    fun `a value listed without a type should tell it`() {
        mapOf(
            listOf("A") to "string",
            listOf(1, 2L) to "integer",
            listOf(1.5) to "number",
            listOf(true) to "boolean",
            listOf("A", 1) to null,
        ).forEach { (values, type) ->
            property(mapOf("enum" to values)).scalar.assert().describedAs("$values").isEqualTo(type)
        }
        property(mapOf("const" to "node")).run {
            scalar.assert().isEqualTo("string")
            values.assert().isEqualTo(listOf("node"))
        }
    }

    @Test
    fun `what is no single scalar should have no scalar type`() {
        listOf(
            Manifest.refSchema("Address"),
            Manifest.refSchema("Payment"),
            Manifest.refSchema("Loop"),
            Manifest.refSchema("Missing"),
            Manifest.arraySchema(STRING),
            mapOf("properties" to emptyMap<String, Any?>()),
            mapOf("type" to listOf("string", "integer")),
            mapOf("anyOf" to listOf(STRING, mapOf("type" to "integer"))),
            // Of one type or not, several alternatives are a union: which one a value is, only the value tells.
            mapOf("anyOf" to listOf(Manifest.refSchema("Status"), STRING)),
            mapOf("type" to "null"),
            mapOf("type" to 1),
            emptyMap<String, Any?>(),
            "not a schema",
        ).forEach { property(it).scalar.assert().describedAs("$it").isNull() }
    }

    @Test
    fun `the properties of a reference and of a part should be the object's own`() {
        val part = objectOf("home_zip" to STRING) + ("required" to listOf("home_zip"))
        val written = Manifest.refSchema("Address") + objectOf("sku" to STRING) + ("allOf" to listOf(part))
        checkNotNull(of(written)).map { it.name to it.required }.assert()
            .containsExactly("sku" to false, "city" to false, "home_zip" to true)
        // A union beside them is not read: which of its properties a value has, only the value tells.
        checkNotNull(of(defs.getValue("Payment") + objectOf("sku" to STRING))).map { it.name }
            .assert().containsExactly("sku")
    }

    @Test
    fun `a mark any part puts on a property should be the property's`() {
        property(Manifest.refSchema("Secret")).writeOnly.assert().isTrue()
        property(Manifest.nullableSchema(Manifest.refSchema("Secret"))).writeOnly.assert().isTrue()
        property(Manifest.refSchema("Status") + ("readOnly" to true)).readOnly.assert().isTrue()
        property(STRING).run {
            writeOnly.assert().isFalse()
            readOnly.assert().isFalse()
        }
        // One name in two parts of one object: the part that marks it is enough, whichever comes first.
        val plain = objectOf("pin" to STRING)
        val marked = objectOf("pin" to STRING + ("writeOnly" to true) + ("readOnly" to true))
        listOf(plain + ("allOf" to listOf(marked)), marked + ("allOf" to listOf(plain))).forEach { schema ->
            checkNotNull(of(schema)).single().run {
                writeOnly.assert().isTrue()
                readOnly.assert().isTrue()
            }
        }
    }

    @Test
    fun `a mark on the object or on a part of it should be each property's`() {
        val pin = objectOf("pin" to STRING)
        val marked = pin + ("writeOnly" to true)
        listOf(marked, objectOf("note" to STRING) + ("allOf" to listOf(marked))).forEach { schema ->
            checkNotNull(of(schema)).forEach { property ->
                property.writeOnly.assert().describedAs("${property.name} of $schema").isTrue()
            }
        }
        checkNotNull(of(pin)).single().writeOnly.assert().isFalse()
    }

    @Test
    fun `only an object should have properties`() {
        of(mapOf("type" to "object")).assert().isEmpty()
        of(STRING).assert().isNull()
        of(emptyMap()).assert().isNull()
        of(Manifest.refSchema("Loop")).assert().isNull()
        of(Manifest.refSchema("Payment")).assert().isNull()
    }

    private companion object {
        val STRING = mapOf("type" to "string")

        fun objectOf(vararg properties: Pair<String, Any?>): Map<String, Any?> =
            mapOf("type" to "object", "properties" to linkedMapOf(*properties))
    }
}
