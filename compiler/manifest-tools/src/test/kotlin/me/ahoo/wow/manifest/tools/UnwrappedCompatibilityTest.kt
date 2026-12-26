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
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test

/**
 * Compatibility checks for `@JsonUnwrapped` (`allOf`) object composition and command-body rollout (#7793).
 */
class UnwrappedCompatibilityTest {
    data class Home(val street: String, val zip: String, val note: String? = null)

    data class HomeWithExtra(val street: String, val zip: String, val note: String? = null, val extra: String? = null)

    data class Work(val desk: String)

    data class OptionalMeta(val tag: String? = null)

    data class DefaultedMeta(val count: Int = 0)

    data class Payee(val name: String)

    data class PayeeWithNote(val name: String, val note: String? = null)

    data class MoveHome(val sku: String, @get:JsonUnwrapped(prefix = "home_") val home: Home)

    data class MoveBare(val sku: String)

    @Suppress("ConstructorParameterNaming")
    data class MoveInlined(
        val sku: String,
        val home_street: String,
        val home_zip: String,
        val home_note: String? = null,
    )

    data class MoveTwo(
        val sku: String,
        @get:JsonUnwrapped(prefix = "home_") val home: Home,
        @get:JsonUnwrapped(prefix = "work_") val work: Work,
    )

    data class MoveTwoReordered(
        val sku: String,
        @get:JsonUnwrapped(prefix = "work_") val work: Work,
        @get:JsonUnwrapped(prefix = "home_") val home: Home,
    )

    data class MoveHomeWithNullable(
        val sku: String,
        @get:JsonUnwrapped(prefix = "home_") val home: Home,
        val note: String? = null,
    )

    data class MoveHomeWithDefaulted(
        val sku: String,
        @get:JsonUnwrapped(prefix = "home_") val home: Home,
        val count: Int = 0,
    )

    data class MoveHomeWithExtra(
        val sku: String,
        @get:JsonUnwrapped(prefix = "home_") val home: HomeWithExtra,
    )

    data class MoveHomeWithComputed(val sku: String, @get:JsonUnwrapped(prefix = "home_") val home: Home) {
        val summary: String get() = "$sku:${home.street}"
    }

    data class MoveWithPayee(
        val sku: String,
        @get:JsonUnwrapped(prefix = "home_") val home: Home,
        val payee: Payee,
    )

    data class MoveWithPayeeNote(
        val sku: String,
        @get:JsonUnwrapped(prefix = "home_") val home: Home,
        val payee: PayeeWithNote,
    )

    data class MoveBareWithOptionalUnwrapped(
        val sku: String,
        @get:JsonUnwrapped(prefix = "meta_") val meta: OptionalMeta,
    )

    data class MoveBareWithDefaultedUnwrapped(
        val sku: String,
        @get:JsonUnwrapped(prefix = "meta_") val meta: DefaultedMeta,
    )

    data class MoveWrapper(val target: MoveHome?)

    data class MoveWrapperWithNullable(val target: MoveHomeWithNullable?)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(PolyBefore.Card::class, name = "card"),
        JsonSubTypes.Type(PolyBefore.Wallet::class, name = "wallet"),
    )
    sealed interface PolyBefore {
        data class Card(val id: String, @get:JsonUnwrapped(prefix = "home_") val home: Home) : PolyBefore

        data class Wallet(val id: String) : PolyBefore
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(PolyAfter.Card::class, name = "card"),
        JsonSubTypes.Type(PolyAfter.Wallet::class, name = "wallet"),
    )
    sealed interface PolyAfter {
        data class Card(
            val id: String,
            @get:JsonUnwrapped(prefix = "home_") val home: Home,
            val note: String? = null,
        ) : PolyAfter

        data class Wallet(val id: String, val note: String? = null) : PolyAfter
    }

    data class PolyCommandBefore(val payment: PolyBefore)

    data class PolyCommandAfter(val payment: PolyAfter)

    private fun manifestOf(
        command: Class<*> = MoveBare::class.java,
        event: Class<*> = MoveBare::class.java,
        state: Class<*> = MoveBare::class.java,
        request: Class<*>? = null,
        response: Class<*>? = null,
    ): Manifest {
        val routes = if (request == null && response == null) {
            emptyList()
        } else {
            listOf(
                ServiceRouteManifest(
                    name = "move",
                    route = RouteManifest("POST", "/shop/move"),
                    request = request?.let { Manifest.refSchema(it.name) },
                    response = response?.let { Manifest.refSchema(it.name) },
                ),
            )
        }
        val fragment = BASELINE.copyWith(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "cart",
                            state = StateManifest(Manifest.schemaRef(state.name)),
                            commands = listOf(
                                CommandManifest(name = "Move", schema = Manifest.schemaRef(command.name)),
                            ),
                            events = listOf(
                                EventManifest(name = "Moved", schema = Manifest.schemaRef(event.name)),
                            ),
                        ),
                    ),
                    routes = routes,
                ),
            ),
            defs = emptyMap(),
        )
        return SchemaIntrospector(javaClass.classLoader).complete(fragment)
    }

    @Test
    fun `removing an unwrapped member breaks commands, route requests, events, and states`() {
        val withHome = manifestOf(command = MoveHome::class.java)
        val bare = manifestOf(command = MoveBare::class.java)
        ManifestCompatibility.compare(withHome, bare).changes.map { it.toString() }.assert()
            .containsExactlyInAnyOrder(
                "BREAKING $CART.commands[Move].schema.home_street: field removed",
                "BREAKING $CART.commands[Move].schema.home_zip: field removed",
                "BREAKING $CART.commands[Move].schema.home_note: field removed",
            )

        val reqWithHome = manifestOf(request = MoveHome::class.java)
        val reqBare = manifestOf(request = MoveBare::class.java)
        ManifestCompatibility.compare(reqWithHome, reqBare).changes.map { it.toString() }.assert()
            .containsExactlyInAnyOrder(
                "BREAKING contexts[shop].routes[move].request.home_street: field removed",
                "BREAKING contexts[shop].routes[move].request.home_zip: field removed",
                "BREAKING contexts[shop].routes[move].request.home_note: field removed",
            )

        val respWithHome = manifestOf(response = MoveHome::class.java)
        val respBare = manifestOf(response = MoveBare::class.java)
        ManifestCompatibility.compare(respWithHome, respBare).changes.map { it.toString() }.assert()
            .containsExactlyInAnyOrder(
                "BREAKING contexts[shop].routes[move].response.home_street: field removed",
                "BREAKING contexts[shop].routes[move].response.home_zip: field removed",
                "ADDITIVE contexts[shop].routes[move].response.home_note: optional field removed",
            )

        val eventWithHome = manifestOf(event = MoveHome::class.java)
        val eventBare = manifestOf(event = MoveBare::class.java)
        ManifestCompatibility.compare(eventWithHome, eventBare).breaking.map { it.path }.assert()
            .containsExactlyInAnyOrder(
                "$CART.events[Moved].schema.home_street",
                "$CART.events[Moved].schema.home_zip",
                "$CART.events[Moved].schema.home_note",
            )

        val stateWithHome = manifestOf(state = MoveHome::class.java)
        val stateBare = manifestOf(state = MoveBare::class.java)
        ManifestCompatibility.compare(stateWithHome, stateBare).breaking.map { it.path }.assert()
            .containsExactlyInAnyOrder(
                "$CART.state.home_street",
                "$CART.state.home_zip",
                "$CART.state.home_note",
            )
    }

    @Test
    fun `inlining or reordering unwrapped members keeps the wire contract unchanged`() {
        val unwrapped = manifestOf(command = MoveHome::class.java)
        val inlined = manifestOf(command = MoveInlined::class.java)
        ManifestCompatibility.compare(unwrapped, inlined).changes.assert().isEmpty()
        ManifestCompatibility.compare(inlined, unwrapped).changes.assert().isEmpty()

        val two = manifestOf(command = MoveTwo::class.java)
        val reordered = manifestOf(command = MoveTwoReordered::class.java)
        ManifestCompatibility.compare(two, reordered).changes.assert().isEmpty()
    }

    @Test
    fun `adding a nullable property beside an unwrapped member is additive for a command rollout, while non-null defaults still break`() {
        val before = manifestOf(command = MoveHome::class.java)
        val directNullable = manifestOf(command = MoveHomeWithNullable::class.java)
        ManifestCompatibility.compare(before, directNullable).changes.map { it.toString() }.assert()
            .containsExactly(
                "ADDITIVE $CART.commands[Move].schema.note: optional field added",
            )

        val directDefaulted = manifestOf(command = MoveHomeWithDefaulted::class.java)
        ManifestCompatibility.compare(before, directDefaulted).changes.map { it.toString() }.assert()
            .containsExactly(
                "BREAKING $CART.commands[Move].schema.count: ${SchemaCompatibility.DEFAULTED_ROLLOUT}",
            )

        val nestedInUnwrapped = manifestOf(command = MoveHomeWithExtra::class.java)
        ManifestCompatibility.compare(before, nestedInUnwrapped).changes.map { it.toString() }.assert()
            .containsExactly(
                "ADDITIVE $CART.commands[Move].schema.home_extra: optional field added",
            )

        val wrappedBefore = manifestOf(command = MoveWrapper::class.java)
        val wrappedAfter = manifestOf(command = MoveWrapperWithNullable::class.java)
        ManifestCompatibility.compare(wrappedBefore, wrappedAfter).changes.map { it.toString() }.assert()
            .containsExactly(
                "ADDITIVE $CART.commands[Move].schema.target.note: optional field added",
            )

        val polyBefore = manifestOf(command = PolyCommandBefore::class.java)
        val polyAfter = manifestOf(command = PolyCommandAfter::class.java)
        ManifestCompatibility.compare(polyBefore, polyAfter).changes.map { it.toString() }.assert()
            .containsExactlyInAnyOrder(
                "ADDITIVE $CART.commands[Move].schema.payment.anyOf[0].note: optional field added",
                "ADDITIVE $CART.commands[Move].schema.payment.anyOf[1].note: optional field added",
            )
    }

    @Test
    fun `computed properties, non-unwrapped children, route requests, and newly unwrapped commands follow their rules`() {
        val before = manifestOf(command = MoveHome::class.java)
        val computed = manifestOf(command = MoveHomeWithComputed::class.java)
        ManifestCompatibility.compare(before, computed).changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE $CART.commands[Move].schema.summary: optional field added")

        val withPayee = manifestOf(command = MoveWithPayee::class.java)
        val withPayeeNote = manifestOf(command = MoveWithPayeeNote::class.java)
        ManifestCompatibility.compare(withPayee, withPayeeNote).changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE $CART.commands[Move].schema.payee.note: optional field added")

        val routeBefore = manifestOf(request = MoveHome::class.java)
        val routeAfter = manifestOf(request = MoveHomeWithNullable::class.java)
        ManifestCompatibility.compare(routeBefore, routeAfter).changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE contexts[shop].routes[move].request.note: optional field added")

        val bare = manifestOf(command = MoveBare::class.java)
        val bareOptional = manifestOf(command = MoveBareWithOptionalUnwrapped::class.java)
        ManifestCompatibility.compare(bare, bareOptional).changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE $CART.commands[Move].schema.meta_tag: optional field added")

        val bareDefaulted = manifestOf(command = MoveBareWithDefaultedUnwrapped::class.java)
        ManifestCompatibility.compare(bare, bareDefaulted).changes.map { it.toString() }.assert()
            .containsExactly(
                "BREAKING $CART.commands[Move].schema.meta_count: ${SchemaCompatibility.DEFAULTED_ROLLOUT}",
            )
    }

    @Test
    fun `open unwrapped member closing, non-property allOf constraints, and cyclic allOf refs are handled cleanly`() {
        val openPart = schema("sku" to STRING) + (
            "allOf" to listOf(schema("home_street" to STRING) + ("additionalProperties" to true))
            )
        val closedPart = schema("sku" to STRING) + ("allOf" to listOf(schema("home_street" to STRING)))
        SchemaCompatibility(mapOf("t" to openPart), mapOf("t" to closedPart))
            .compare("s", "#/\$defs/t", "#/\$defs/t").map { it.toString() }.assert()
            .containsExactly("BREAKING s{}: no value accepted any more")
        SchemaCompatibility(mapOf("t" to closedPart), mapOf("t" to openPart))
            .compare("s", "#/\$defs/t", "#/\$defs/t").map { it.toString() }.assert()
            .containsExactly("ADDITIVE s{}: values accepted")

        // Nested residual object constraints inside allOf parts are still compared.
        val nestedBefore = schema("sku" to STRING) + (
            "allOf" to listOf(
                schema("a" to STRING) + mapOf(
                    "minProperties" to 1,
                    "allOf" to listOf(mapOf("maxProperties" to 5)),
                ),
            )
            )
        val nestedAfter = schema("sku" to STRING) + (
            "allOf" to listOf(
                schema("a" to STRING) + mapOf(
                    "minProperties" to 2,
                    "allOf" to listOf(mapOf("maxProperties" to 4)),
                ),
            )
            )
        SchemaCompatibility(mapOf("t" to nestedBefore), mapOf("t" to nestedAfter))
            .compare("s", "#/\$defs/t", "#/\$defs/t").map { it.toString() }.assert()
            .containsExactlyInAnyOrder(
                "BREAKING s.allOf[0]: minProperties raised from 1 to 2",
                "BREAKING s.allOf[0].allOf[0]: maxProperties lowered from 5 to 4",
            )

        // A readOnly property reached through $ref on an unwrapped command remains additive.
        val readOnlyRef = mapOf("\$ref" to "#/\$defs/Computed")
        val withRefComputed = closedPart + ("properties" to mapOf("sku" to STRING, "label" to readOnlyRef))
        SchemaCompatibility(
            mapOf("t" to closedPart),
            mapOf("t" to withRefComputed, "Computed" to STRING + ("readOnly" to true)),
        ).compare("s", "#/\$defs/t", "#/\$defs/t", commandBody = true).map { it.toString() }.assert()
            .containsExactly("ADDITIVE s.label: optional field added")

        val twoConstraints = mapOf("allOf" to listOf(STRING + ("minLength" to 1), mapOf("maxLength" to 8)))
        val oneConstraint = mapOf("allOf" to listOf(STRING + ("minLength" to 1)))
        SchemaCompatibility(mapOf("t" to twoConstraints), mapOf("t" to oneConstraint))
            .compare("s", "#/\$defs/t", "#/\$defs/t").map { it.toString() }.assert()
            .containsExactly("ADDITIVE s.allOf[1]: member removed")
        SchemaCompatibility(mapOf("t" to oneConstraint), mapOf("t" to twoConstraints))
            .compare("s", "#/\$defs/t", "#/\$defs/t").map { it.toString() }.assert()
            .containsExactly("BREAKING s.allOf[1]: member added")

        val cyclic = mapOf("allOf" to listOf(mapOf("\$ref" to "#/\$defs/Node")))
        val cyclicObj = mapOf(
            "type" to "object",
            "properties" to mapOf("sku" to STRING),
            "allOf" to listOf(mapOf("\$ref" to "#/\$defs/Obj")),
        )
        SchemaCompatibility(mapOf("Node" to cyclic), mapOf("Node" to cyclic))
            .compare("s", "#/\$defs/Node", "#/\$defs/Node", commandBody = true).assert().isEmpty()
        SchemaCompatibility(mapOf("Obj" to cyclicObj), mapOf("Obj" to cyclicObj))
            .compare("s", "#/\$defs/Obj", "#/\$defs/Obj", commandBody = true).assert().isEmpty()
    }

    @Test
    fun `allOf-only wrappers, multiple additionalProperties parts, and non-object allOf wrappers are judged accurately`() {
        // Finding 1: an allOf-only polymorphic subtype wrapper (no top-level properties/x-wow-class) detects open <-> closed.
        val discriminator = schema("kind" to mapOf("const" to "card"), required = listOf("kind"))
        val wrapper = mapOf("allOf" to listOf(mapOf("\$ref" to "#/\$defs/Card"), discriminator))
        val openCard = schema("number" to STRING) + ("additionalProperties" to true)
        val closedCard = schema("number" to STRING)
        SchemaCompatibility(mapOf("t" to wrapper, "Card" to openCard), mapOf("t" to wrapper, "Card" to closedCard))
            .compare("s", "#/\$defs/t", "#/\$defs/t").map { it.toString() }.assert()
            .containsExactly("BREAKING s{}: no value accepted any more")
        SchemaCompatibility(mapOf("t" to wrapper, "Card" to closedCard), mapOf("t" to wrapper, "Card" to openCard))
            .compare("s", "#/\$defs/t", "#/\$defs/t", direction = SchemaDirection.OUTPUT).map { it.toString() }.assert()
            .containsExactly("BREAKING s{}: values accepted")

        // Finding 2: when two allOf object parts both declare additionalProperties, neither is silently dropped.
        val twoAdditionalBefore = schema("sku" to STRING) + (
            "allOf" to listOf(
                schema("a" to STRING) + ("additionalProperties" to STRING),
                schema("b" to STRING) + ("additionalProperties" to mapOf("type" to "number")),
            )
            )
        val twoAdditionalAfter = schema("sku" to STRING) + (
            "allOf" to listOf(
                schema("a" to STRING) + ("additionalProperties" to STRING),
                schema("b" to STRING) + ("additionalProperties" to mapOf("type" to "integer")),
            )
            )
        SchemaCompatibility(mapOf("t" to twoAdditionalBefore), mapOf("t" to twoAdditionalAfter))
            .compare("s", "#/\$defs/t", "#/\$defs/t").map { it.toString() }.assert()
            .contains("BREAKING s.allOf[1]{}: type narrowed from [number] to [integer]")

        // Finding 3: a nested non-object constraint wrapper inside allOf is not treated as an unwrapped member.
        val constraintWrapper = schema("sku" to STRING) + (
            "allOf" to listOf(mapOf("allOf" to listOf(mapOf("minProperties" to 1))))
            )
        val constraintWrapperWithNullable = constraintWrapper + (
            "properties" to mapOf("sku" to STRING, "note" to mapOf("type" to listOf("string", "null")))
            )
        SchemaCompatibility(mapOf("t" to constraintWrapper), mapOf("t" to constraintWrapperWithNullable))
            .compare("s", "#/\$defs/t", "#/\$defs/t", commandBody = true).map { it.toString() }.assert()
            .containsExactly("ADDITIVE s.note: optional field added")
    }
}
