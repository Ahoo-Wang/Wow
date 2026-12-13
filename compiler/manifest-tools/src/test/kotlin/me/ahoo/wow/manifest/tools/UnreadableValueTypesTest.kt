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

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.exc.InvalidDefinitionException
import java.util.Optional
import java.util.function.Supplier

/**
 * A payload class that reads a value Jackson can only bind to its placeholder `AbstractDeserializer` (such as a Kotlin
 * function type `() -> Unit` or `(Int) -> String`, #9178): Wow's JSON writes `{}` and fails when reading it back. The
 * build refuses it on states, events, commands, route responses and nested values, while `Supplier` keeps its
 * `UnknownSerializer` refusal and a class ignoring the function with a default builds where allowed.
 */
class UnreadableValueTypesTest {
    data class PlainState(val id: String)

    data class CrateArmed(val note: String, val onArm: () -> Unit = {})

    data class CrateMapped(val note: String, val name: (Int) -> String = { "" })

    data class CrateHolder(val id: String, val armed: CrateArmed)

    data class CrateCallbacks(val id: String, val callbacks: List<() -> Unit> = emptyList())

    data class CrateCallbackMap(val id: String, val callbacks: Map<String, () -> Unit> = emptyMap())

    data class CrateCallbackRef(val id: String, val callback: Optional<() -> Unit> = Optional.empty())

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = CallbackAction::class, name = "cb"))
    sealed interface Action

    data class CallbackAction(val run: () -> Unit = {}) : Action

    data class CrateAction(val id: String, val action: Action)

    @JsonDeserialize(`as` = ReadAsImpl::class)
    interface ReadAsAction {
        val run: () -> Unit
    }

    data class ReadAsImpl(override val run: () -> Unit = {}) : ReadAsAction

    data class CrateReadAs(val id: String, val action: ReadAsAction)

    data class CrateIgnored(val note: String, @JsonIgnore val onArm: () -> Unit = {})

    data class CrateSupplied(val note: String, val supply: Supplier<String> = Supplier { "" })

    private fun fragment(
        state: Class<*> = PlainState::class.java,
        command: Class<*>? = null,
        event: Class<*>? = null,
        response: Class<*>? = null,
    ) = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "crate",
                        state = StateManifest(schemaRef(state.name)),
                        commands = listOfNotNull(command).map { CommandManifest("Arm", schema = schemaRef(it.name)) },
                        events = listOfNotNull(event).map { EventManifest("Armed", schema = schemaRef(it.name)) },
                    ),
                ),
                routes = listOfNotNull(response).map {
                    ServiceRouteManifest(
                        name = "show",
                        route = RouteManifest("GET", "/show"),
                        response = mapOf("\$ref" to schemaRef(it.name)),
                    )
                },
            ),
        ),
    )

    private fun complete(
        state: Class<*> = PlainState::class.java,
        command: Class<*>? = null,
        event: Class<*>? = null,
        response: Class<*>? = null,
        overrides: Map<String, String> = emptyMap(),
    ): Manifest = SchemaIntrospector(javaClass.classLoader, overrides, WrittenModels())
        .complete(fragment(state, command, event, response))

    @Test
    fun `a Kotlin function type's own reader kind is UNREADABLE, not CUSTOM`() {
        val model = WrittenModel.of(Function0::class.java)
        model.objectOf(model.root)!!.readerKind.assert().isEqualTo(WrittenNode.ReaderKind.UNREADABLE)
    }

    @Test
    fun `a payload class reading a Kotlin function type is refused on event, command, state, route response and nested holder`() {
        val json = StateJson.mapper.writeValueAsString(CrateArmed("n"))
        json.assert().isEqualTo("""{"note":"n","onArm":{}}""")
        assertThrows<InvalidDefinitionException> {
            StateJson.mapper.readValue(json, CrateArmed::class.java)
        }

        val cases = mapOf(
            "event" to assertThrows<IllegalStateException> { complete(event = CrateArmed::class.java) },
            "command" to assertThrows<IllegalStateException> { complete(command = CrateArmed::class.java) },
            "state" to assertThrows<IllegalStateException> { complete(state = CrateArmed::class.java) },
            "route response" to assertThrows<IllegalStateException> { complete(response = CrateArmed::class.java) },
            "one-arg closure" to assertThrows<IllegalStateException> { complete(event = CrateMapped::class.java) },
            "nested holder" to assertThrows<IllegalStateException> { complete(state = CrateHolder::class.java) },
        )
        cases.forEach { (label, error) ->
            error.message.assert().describedAs(label).contains(
                "Payloads whose classes read a value Wow's JSON has no reader for",
                "kotlin.jvm.functions.Function",
            )
        }

        assertThrows<IllegalStateException> { complete(event = CrateCallbacks::class.java) }.message.assert()
            .contains(
                "Payloads whose classes read a value Wow's JSON has no reader for",
                "kotlin.jvm.functions.Function0",
            )
        assertThrows<IllegalStateException> { complete(event = CrateCallbackMap::class.java) }.message.assert()
            .contains("callbacks{}", "kotlin.jvm.functions.Function0")
        assertThrows<IllegalStateException> { complete(event = CrateCallbackRef::class.java) }.message.assert()
            .contains("callback", "kotlin.jvm.functions.Function0")
        assertThrows<IllegalStateException> { complete(event = CrateAction::class.java) }.message.assert()
            .contains("action<CallbackAction>.run", "kotlin.jvm.functions.Function0")
        assertThrows<IllegalStateException> {
            WrittenModelRefusals.requireSupported(
                all = emptyList(),
                statesAndEvents = listOf(CrateReadAs::class.java),
                commands = emptyList(),
                declared = emptySet(),
                models = WrittenModels(),
            )
        }.message.assert().contains("action.run", "kotlin.jvm.functions.Function0")
    }

    @Test
    fun `declared schema overrides for the property, value type, or owner bypass unreadable value refusal`() {
        val objSchema = """{"type":"object"}"""
        complete(
            command = CrateArmed::class.java,
            overrides = mapOf("${CrateArmed::class.java.name}#onArm" to objSchema),
        ).defs.assert().isNotEmpty()
        complete(
            command = CrateArmed::class.java,
            overrides = mapOf(Function0::class.java.name to objSchema),
        ).defs.assert().isNotEmpty()
        complete(
            command = CrateHolder::class.java,
            overrides = mapOf(CrateArmed::class.java.name to objSchema),
        ).defs.assert().isNotEmpty()
    }

    @Test
    fun `a class ignoring the function with a default builds on command and response, and Supplier keeps its UnknownSerializer message`() {
        complete(
            command = CrateIgnored::class.java,
            response = CrateIgnored::class.java,
        ).defs.assert().isNotEmpty()

        val supplierError = assertThrows<IllegalStateException> { complete(event = CrateSupplied::class.java) }
        supplierError.message.assert().contains(
            "Contract types use shapes Wow's schema generation refuses",
            "java.util.function.Supplier",
            "UnknownSerializer",
        )
    }
}
