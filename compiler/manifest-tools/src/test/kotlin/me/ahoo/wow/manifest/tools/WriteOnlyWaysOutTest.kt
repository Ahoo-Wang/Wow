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
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A sealed command value written as `{type id: value}`, its ids its nested classes' names (`Payment$Card`). */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
sealed interface Payment {
    data class Card(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val cvv: String) : Payment

    data class Cash(val amount: Int) : Payment
}

data class Settle(val payment: Payment)

/** A tree of a command, each node holding a write-only value. */
data class Branch(val next: Branch?, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: String)

data class Prune(val branch: Branch)

data class Stock(val items: List<String>)

/**
 * A command's schema is not refused for a removal below a union (its schedule's command is answered null), but the
 * build's other write-only refusals hold for a command too (#7711): no read reaches below a name no query path takes
 * or a recursive reference, and a mark on no property names no property. Each says what to change.
 */
class WriteOnlyWaysOutTest {
    private fun refusal(command: Class<*>, overrides: Map<String, String> = emptyMap()): String {
        val fragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "plan",
                            state = StateManifest(Manifest.schemaRef(Purse::class.java.name)),
                            commands = listOf(CommandManifest("Do", schema = Manifest.schemaRef(command.name))),
                        ),
                    ),
                ),
            ),
        )
        return assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, overrides).complete(fragment)
        }.message.orEmpty()
    }

    @Test
    fun `a command's write-only refusal other than the union's names what to change`() {
        refusal(Settle::class.java).assert()
            .contains("below a name no query path takes", "@JsonTypeName", "schedules answer the command null")
        refusal(Prune::class.java).assert().contains("Branch", "hold the tree flat", "out of the recursive type")
        val items = """{"type":"array","items":{"type":"string","writeOnly":true}}"""
        refusal(Stock::class.java, mapOf("${Stock::class.java.name}#items" to items)).assert()
            .contains("a write-only mark on no property", "mark the property that holds the value write-only")
        // Out-of-dialect keywords (`patternProperties`, non-array `allOf`) are refused directly by the schema dialect.
        val unread = """{"type":"object","patternProperties":{"^x":""" +
            """{"type":"object","properties":{"p":{"type":"string","writeOnly":true}}}}}"""
        assertThrows<IllegalArgumentException> {
            SchemaIntrospector(javaClass.classLoader, mapOf("${Stock::class.java.name}#items" to unread))
                .complete(SchemaIntrospectorFixtures.commandFragment(Stock::class.java))
        }.message.assert().contains("patternProperties")
        // `properties` of a schema whose `type` names no object: its type is what to change.
        val unnamed = """{"type":"array","properties":{"p":{"type":"string","writeOnly":true}}}"""
        refusal(Stock::class.java, mapOf("${Stock::class.java.name}#items" to unnamed)).assert()
            .contains("below properties, which no walk reads", "its type names no object", "name object in it")
        // `items` of a schema whose `type` names no array: its type is what to change.
        val itemsOfNoArray = """{"type":"object","items":{"type":"object","properties":""" +
            """{"p":{"type":"string","writeOnly":true}}}}"""
        refusal(Stock::class.java, mapOf("${Stock::class.java.name}#items" to itemsOfNoArray)).assert()
            .contains("below items, which no walk reads", "its type names no array", "name array in it")
        val allOfObject = """{"allOf":{"type":"object","properties":{"p":{"type":"string","writeOnly":true}}}}"""
        assertThrows<IllegalArgumentException> {
            SchemaIntrospector(javaClass.classLoader, mapOf("${Stock::class.java.name}#items" to allOfObject))
                .complete(SchemaIntrospectorFixtures.commandFragment(Stock::class.java))
        }.message.assert().contains("allOf")
        // A mark on the payload itself: its properties are what to mark.
        val root = """{"type":"object","writeOnly":true,"properties":{"items":{"type":"string"}}}"""
        refusal(Stock::class.java, mapOf(Stock::class.java.name to root)).assert()
            .contains("a write-only mark on no property", "a payload is never removed whole")
    }
}
