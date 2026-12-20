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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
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
import tools.jackson.databind.annotation.JsonAppend

/**
 * Compatibility checks for open and closed object schemas (#7794): a schema that accepts an object and names its
 * class (`x-wow-class`) or lists `properties`, with `additionalProperties` absent, is closed (as `SensitiveSchemas`
 * and `ManifestSchemaReader` read it). A free object with neither stays open.
 */
class OpenClassCompatibilityTest {
    class OpenOrder(val sku: String) {
        private val extras = linkedMapOf<String, Any?>()

        @JsonAnyGetter
        fun extras(): Map<String, Any?> = extras

        @JsonAnySetter
        fun put(name: String, value: Any?) {
            extras[name] = value
        }
    }

    @JsonAppend(attrs = [JsonAppend.Attr(value = "appended")])
    data class AppendedOrder(val sku: String)

    data class ClosedOrder(val sku: String)

    data class Holder(val order: OpenOrder?)

    data class ClosedHolder(val order: ClosedOrder?)

    private fun manifestOf(
        command: Class<*> = ClosedOrder::class.java,
        event: Class<*> = ClosedOrder::class.java,
        state: Class<*> = ClosedOrder::class.java,
        request: Class<*>? = null,
        response: Class<*>? = null,
    ): Manifest {
        val routes = if (request == null && response == null) {
            emptyList()
        } else {
            listOf(
                ServiceRouteManifest(
                    name = "echo",
                    route = RouteManifest("POST", "/shop/echo"),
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
                                CommandManifest(name = "Place", schema = Manifest.schemaRef(command.name)),
                            ),
                            events = listOf(
                                EventManifest(name = "Placed", schema = Manifest.schemaRef(event.name)),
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

    private fun changes(old: Any?, new: Any?, direction: SchemaDirection = SchemaDirection.INPUT): List<String> =
        SchemaCompatibility(mapOf("t" to old), mapOf("t" to new))
            .compare("s", "#/\$defs/t", "#/\$defs/t", direction = direction)
            .map { it.toString() }

    @Test
    fun `a command dropping its any-getter or JsonAppend breaks, and gaining one is additive`() {
        val open = manifestOf(command = OpenOrder::class.java)
        val appended = manifestOf(command = AppendedOrder::class.java)
        val closed = manifestOf(command = ClosedOrder::class.java)

        ManifestCompatibility.compare(open, closed).changes.map { it.toString() }.assert()
            .containsExactly("BREAKING $CART.commands[Place].schema{}: no value accepted any more")
        ManifestCompatibility.compare(appended, closed).changes.map { it.toString() }.assert()
            .containsExactly("BREAKING $CART.commands[Place].schema{}: no value accepted any more")
        ManifestCompatibility.compare(closed, open).changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE $CART.commands[Place].schema{}: values accepted")
    }

    @Test
    fun `an event or state changing between open and closed breaks stored records or readers`() {
        val openEvent = manifestOf(event = OpenOrder::class.java)
        val closedEvent = manifestOf(event = ClosedOrder::class.java)

        ManifestCompatibility.compare(openEvent, closedEvent).breaking.map { it.path }.assert()
            .containsExactly("$CART.events[Placed].schema{}")
        ManifestCompatibility.compare(closedEvent, openEvent).breaking.map { it.path }.assert()
            .containsExactly("$CART.events[Placed].schema{}")

        val openState = manifestOf(state = OpenOrder::class.java)
        val closedState = manifestOf(state = ClosedOrder::class.java)

        ManifestCompatibility.compare(openState, closedState).breaking.map { it.path }.assert()
            .containsExactly("$CART.state{}")
        ManifestCompatibility.compare(closedState, openState).breaking.map { it.path }.assert()
            .containsExactly("$CART.state{}")
    }

    @Test
    fun `a service route request and response judge open and closed by direction`() {
        val openReq = manifestOf(request = OpenOrder::class.java)
        val closedReq = manifestOf(request = ClosedOrder::class.java)
        ManifestCompatibility.compare(openReq, closedReq).changes.map { it.toString() }.assert()
            .containsExactly("BREAKING contexts[shop].routes[echo].request{}: no value accepted any more")
        ManifestCompatibility.compare(closedReq, openReq).changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE contexts[shop].routes[echo].request{}: values accepted")

        val openResp = manifestOf(response = OpenOrder::class.java)
        val closedResp = manifestOf(response = ClosedOrder::class.java)
        ManifestCompatibility.compare(openResp, closedResp).changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE contexts[shop].routes[echo].response{}: no value accepted any more")
        ManifestCompatibility.compare(closedResp, openResp).changes.map { it.toString() }.assert()
            .containsExactly("BREAKING contexts[shop].routes[echo].response{}: values accepted")
    }

    @Test
    fun `a nullable open class reference becoming closed breaks an input`() {
        val open = manifestOf(command = Holder::class.java)
        val closed = manifestOf(command = ClosedHolder::class.java)

        ManifestCompatibility.compare(open, closed).changes.map { it.toString() }.assert()
            .containsExactly("BREAKING $CART.commands[Place].schema.order{}: no value accepted any more")
    }

    @Test
    fun `absent additionalProperties on a closed object equals explicit false, and class-only objects are closed`() {
        val closedByProperties = schema("a" to STRING)
        val closedExplicit = closedByProperties + ("additionalProperties" to false)
        changes(closedByProperties, closedExplicit).assert().isEmpty()
        changes(closedExplicit, closedByProperties).assert().isEmpty()

        val closedClassOnly = mapOf("type" to "object", "x-wow-class" to "shop.Dot")
        val openClassOnly = closedClassOnly + ("additionalProperties" to true)
        changes(openClassOnly, closedClassOnly, SchemaDirection.INPUT).assert()
            .containsExactly("BREAKING s{}: no value accepted any more")
        changes(closedClassOnly, openClassOnly, SchemaDirection.OUTPUT).assert()
            .containsExactly("BREAKING s{}: values accepted")
    }

    @Test
    fun `typed additionalProperties removed and free object narrowed to closed object both break`() {
        val typed = schema("a" to STRING) + ("additionalProperties" to mapOf("type" to "integer"))
        val closed = schema("a" to STRING)
        changes(typed, closed, SchemaDirection.INPUT).assert()
            .containsExactly("BREAKING s{}: no value accepted any more")
        changes(closed, typed, SchemaDirection.INPUT).assert()
            .containsExactly("ADDITIVE s{}: values accepted")
        changes(closed, typed, SchemaDirection.OUTPUT).assert()
            .containsExactly("BREAKING s{}: values accepted")

        val free = mapOf("type" to "object")
        changes(free, closed, SchemaDirection.INPUT).assert().containsExactlyInAnyOrder(
            "BREAKING s{}: no value accepted any more",
            "ADDITIVE s.a: optional field added",
        )
    }

    @Test
    fun `non-object schemas with x-wow-class do not compare additionalProperties`() {
        val plainArray = mapOf("type" to "array")
        val classArray = mapOf("type" to "array", "x-wow-class" to "shop.Items")
        changes(plainArray, classArray).assert().isEmpty()
        changes(classArray, plainArray).assert().isEmpty()

        val string = STRING
        val closed = schema("a" to STRING)
        changes(string, closed).assert().containsExactlyInAnyOrder(
            "BREAKING s: type narrowed from [string] to [object]",
            "ADDITIVE s.a: optional field added",
        )
        // Open object vs non-object still compares explicit additionalProperties without falsely closing the string.
        val open = schema("a" to STRING) + ("additionalProperties" to true)
        changes(open, string).assert().containsExactlyInAnyOrder(
            "BREAKING s: type narrowed from [object] to [string]",
            "BREAKING s.a: field removed",
        )
        // Absent items on an array remains open (accepting any element).
        val anyItems = mapOf("type" to "array")
        val stringItems = mapOf("type" to "array", "items" to STRING)
        changes(anyItems, stringItems).assert().containsExactly("BREAKING s[]: type narrowed from any to [string]")
        changes(stringItems, anyItems).assert().containsExactly("ADDITIVE s[]: type widened from [string] to any")
    }

    @Test
    fun `map additionalProperties referencing a changed definition is still compared`() {
        val map = mapOf("type" to "object", "additionalProperties" to mapOf("\$ref" to "#/\$defs/Item"))
        SchemaCompatibility(
            mapOf("t" to map, "Item" to schema("a" to STRING, "b" to STRING)),
            mapOf("t" to map, "Item" to schema("a" to STRING)),
        ).compare("s", "#/\$defs/t", "#/\$defs/t").map { it.toString() }.assert()
            .containsExactly("BREAKING s{}.b: field removed")
    }
}
