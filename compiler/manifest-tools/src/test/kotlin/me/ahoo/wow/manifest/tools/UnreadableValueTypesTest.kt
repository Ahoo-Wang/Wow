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
import com.fasterxml.jackson.annotation.JsonUnwrapped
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
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenNode
import me.ahoo.wow.manifest.tools.probe.WrittenModelRefusals
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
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

    interface Payment {
        val amount: Long
    }

    data class CratePayment(val id: String, val payment: Payment)

    data class CratePaymentList(val id: String, val payments: List<Payment>)

    data class CrateSupplied(val note: String, val supply: Supplier<String> = Supplier { "" })

    data class PairOfFn(val id: String, val pair: Pair<String, () -> Unit> = "a" to {})

    data class PairOfArmed(val id: String, val pair: Pair<String, CrateArmed> = "a" to CrateArmed("n"))

    data class TripleOfFn(val id: String, val triple: Triple<String, Int, () -> Unit> = Triple("a", 1, {}))

    data class PairOfFnList(val id: String, val pair: Pair<String, List<() -> Unit>> = "a" to emptyList())

    data class ListOfFnPair(val id: String, val pairs: List<Pair<String, () -> Unit>> = emptyList())

    data class NestedPairOfFn(val id: String, val pair: Pair<Pair<String, () -> Unit>, Int> = ("a" to {}) to 1)

    data class UnwrappedPairOfFn(val id: String, @field:JsonUnwrapped val pair: Pair<String, () -> Unit> = "a" to {})

    data class ValidPlatformWrappers(
        val id: String,
        val pair: Pair<String, String> = "a" to "b",
        val anyPair: Pair<String, Any> = "a" to "b",
        val triple: Triple<String, Int, Boolean> = Triple("a", 1, true),
        val intRange: IntRange = 1..3,
        val longRange: LongRange = 1L..3L,
    )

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
    fun `declared schema overrides never bypass unreadable value refusal on states, events, or commands, only write-only responses`() {
        val objSchema = """{"type":"object"}"""
        val functionCases = listOf(
            "property override" to Triple(CrateArmed::class.java, mapOf("${CrateArmed::class.java.name}#onArm" to objSchema), Function0::class.java.name),
            "value type override" to Triple(CrateArmed::class.java, mapOf(Function0::class.java.name to objSchema), Function0::class.java.name),
            "owner override" to Triple(CrateHolder::class.java, mapOf(CrateArmed::class.java.name to objSchema), Function0::class.java.name),
            "interface property override" to Triple(CratePayment::class.java, mapOf(Payment::class.java.name to objSchema), Payment::class.java.name),
            "interface list override" to Triple(CratePaymentList::class.java, mapOf(Payment::class.java.name to objSchema), Payment::class.java.name),
        )
        functionCases.forEach { (label, spec) ->
            val (type, overrides, unreadable) = spec
            mapOf(
                "state ($label)" to { complete(state = type, overrides = overrides) },
                "event ($label)" to { complete(event = type, overrides = overrides) },
                "command ($label)" to { complete(command = type, overrides = overrides) },
            ).forEach { (caseLabel, run) ->
                assertThrows<IllegalStateException>(caseLabel) { run() }.message.assert()
                    .describedAs(caseLabel)
                    .contains("Payloads whose classes read a value Wow's JSON has no reader for", unreadable)
            }
            // Write-only service route responses are never read back by Wow's JSON, so a declared schema still stands.
            complete(response = type, overrides = overrides).defs.assert().describedAs("response ($label)").isNotEmpty()
        }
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

    @Test
    fun `unreadable values inside platform wrappers like Pair and Triple are refused while valid platform wrappers pass`() {
        val pairJson = StateJson.mapper.writeValueAsString(PairOfFn("1"))
        pairJson.assert().isEqualTo("""{"id":"1","pair":{"first":"a","second":{}}}""")
        assertThrows<InvalidDefinitionException> {
            StateJson.mapper.readValue(pairJson, PairOfFn::class.java)
        }
        val armedJson = StateJson.mapper.writeValueAsString(PairOfArmed("1"))
        assertThrows<InvalidDefinitionException> {
            StateJson.mapper.readValue(armedJson, PairOfArmed::class.java)
        }

        val cases = mapOf(
            "event Pair<String, () -> Unit>" to assertThrows<IllegalStateException> {
                complete(event = PairOfFn::class.java)
            },
            "state Pair<String, () -> Unit>" to assertThrows<IllegalStateException> {
                complete(state = PairOfFn::class.java)
            },
            "command Pair<String, () -> Unit>" to assertThrows<IllegalStateException> {
                complete(command = PairOfFn::class.java)
            },
            "route response Pair<String, () -> Unit>" to assertThrows<IllegalStateException> {
                complete(response = PairOfFn::class.java)
            },
            "event Pair<String, CrateArmed>" to assertThrows<IllegalStateException> {
                complete(event = PairOfArmed::class.java)
            },
            "event Triple<String, Int, () -> Unit>" to assertThrows<IllegalStateException> {
                complete(event = TripleOfFn::class.java)
            },
            "event Pair<String, List<() -> Unit>>" to assertThrows<IllegalStateException> {
                complete(event = PairOfFnList::class.java)
            },
            "event List<Pair<String, () -> Unit>>" to assertThrows<IllegalStateException> {
                complete(event = ListOfFnPair::class.java)
            },
            "event nested Pair<Pair<String, () -> Unit>, Int>" to assertThrows<IllegalStateException> {
                complete(event = NestedPairOfFn::class.java)
            },
            "event @JsonUnwrapped Pair<String, () -> Unit>" to assertThrows<IllegalStateException> {
                complete(event = UnwrappedPairOfFn::class.java)
            },
        )
        cases.forEach { (label, error) ->
            error.message.assert().describedAs(label).contains(
                "Payloads whose classes read a value Wow's JSON has no reader for",
                "kotlin.jvm.functions.Function0",
            )
        }

        complete(
            state = ValidPlatformWrappers::class.java,
            event = ValidPlatformWrappers::class.java,
            command = ValidPlatformWrappers::class.java,
            response = ValidPlatformWrappers::class.java,
        ).defs.assert().isNotEmpty()
    }
}
