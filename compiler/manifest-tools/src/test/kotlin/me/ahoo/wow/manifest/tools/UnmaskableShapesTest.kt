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
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The `@Sensitive` shapes the build admitted and no read can mask (#7504, with #7529's map key): a sensitive value
 * written as no string, a list of maps of sensitive values, alternatives that mask one path by two rules, and a
 * sensitive value type as a map's key. Each is refused at generation, naming the payload and the path or the property,
 * in a state, an event and a command alike.
 */
class UnmaskableShapesTest {
    @JvmInline
    @Sensitive(SensitivityLevel.CONFIDENTIAL)
    value class IntPin(val value: Int)

    @JvmInline
    @Sensitive(SensitivityLevel.CONFIDENTIAL)
    value class Code(val value: String)

    data class Pins(val pin: IntPin)

    /** A property never answered (`writeOnly`), so never masked: not looked into. */
    data class WrittenPins(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: IntPin, val name: String)

    data class MapLists(val maps: List<Map<String, Code>>)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Mark {
        data class Loud(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val code: String) : Mark

        data class Soft(@field:Sensitive(SensitivityLevel.DISPLAY) val code: String) : Mark
    }

    data class Marks(val mark: Mark)

    data class Keyed(val byCode: Map<Code, String>)

    data class NestedKeyed(val groups: List<Map<Code, Long>>)

    /** The shapes a read masks, beside them: strings in a list, a map's values, nested lists, alternatives agreeing. */
    data class Maskable(val codes: List<Code>, val byName: Map<String, Code>, val nested: List<List<Code>>)

    private val overrides = mapOf(Code::class.java.name to """{"type":"string"}""")

    private fun complete(fragment: Manifest): Manifest = SchemaIntrospector(javaClass.classLoader, overrides)
        .complete(fragment)

    private fun refusal(fragment: Manifest): String =
        assertThrows<IllegalStateException> { complete(fragment) }.message.orEmpty()

    private fun held(type: Class<*>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "plan",
                        state = StateManifest(schemaRef(Maskable::class.java.name)),
                        commands = listOf(CommandManifest("Set", schema = schemaRef(type.name))),
                        events = listOf(EventManifest("Changed", schema = schemaRef(type.name))),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun `a sensitive value written as no string should fail the generation, in a state, an event and a command`() {
        refusal(stateFragment(Pins::class.java)).assert().contains("shop.plan state: state.pin", "integer")
        refusal(held(Pins::class.java)).assert()
            .contains("shop.plan event Changed: body.pin", "shop.plan command Set: body.pin", "integer")
        complete(stateFragment(WrittenPins::class.java)).defs.assert().containsKey(WrittenPins::class.java.name)
    }

    @Test
    fun `a list of maps of sensitive values should fail the generation`() {
        refusal(stateFragment(MapLists::class.java)).assert().contains("shop.plan state: state.maps", "array")
    }

    @Test
    fun `alternatives that mask one path by two rules should fail the generation`() {
        refusal(stateFragment(Marks::class.java)).assert().contains("shop.plan state: state.mark", "code")
    }

    @Test
    fun `a sensitive value type as a map's key should fail the generation, naming the property and the key`() {
        val keyed = "${Keyed::class.java.name}.byCode"
        refusal(stateFragment(Keyed::class.java)).assert()
            .contains("$keyed keys a map by the sensitive value type ${Code::class.java.name}")
        refusal(stateFragment(NestedKeyed::class.java)).assert()
            .contains("${NestedKeyed::class.java.name}.groups keys a map by the sensitive value type")
    }

    /** A wallet whose cards' schema the module declares (`schemaOverrides`), which may use any keyword. */
    data class Wallet(val cards: Map<String, String>)

    @Test
    fun `a sensitive value below a keyword no walk reads should fail the generation, naming the keyword`() {
        val card = """{"type":"object","properties":{"number":{"type":"string",""" +
            """"x-wow-sensitive":{"level":"confidential"}}}}"""
        val declared = mapOf(
            "patternProperties" to """{"type":"object","patternProperties":{"^.+$":$card}}""",
            "then" to """{"type":"object","if":{"required":["kind"]},"then":$card}""",
            "contains" to """{"type":"array","contains":$card}""",
            "items" to """{"type":"array","items":[$card]}""",
        )
        declared.forEach { (keyword, schema) ->
            val overrides = overrides + ("${Wallet::class.java.name}#cards" to schema)
            assertThrows<IllegalStateException> {
                SchemaIntrospector(javaClass.classLoader, overrides).complete(stateFragment(Wallet::class.java))
            }.message.assert().describedAs(keyword)
                .contains("shop.plan state: state.cards holds a @Sensitive value below $keyword, which no read walks")
        }
    }

    @Test
    fun `the shapes a read masks should still be marked`() {
        val properties = complete(stateFragment(Maskable::class.java)).defs[Maskable::class.java.name]
            .let { (it as Map<*, *>)["properties"] as Map<*, *> }
        listOf("codes", "byName", "nested").forEach { name ->
            (properties[name] as Map<*, *>)["x-wow-sensitive"].assert().describedAs(name)
                .isEqualTo(mapOf("level" to "confidential"))
        }
    }
}
