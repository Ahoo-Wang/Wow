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
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.JsonReadFailures
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.DeserializationFeature

data class NestedLeaf(val street: String, val zip: String)

data class PrefixedMiddle(val floor: String, @get:JsonUnwrapped(prefix = "s_") val site: NestedLeaf)

/** A prefix on both levels. */
data class PrefixedBoth(val sku: String, @get:JsonUnwrapped(prefix = "o_") val middle: PrefixedMiddle)

data class SuffixedMiddle(val floor: String, @get:JsonUnwrapped(suffix = "_s") val site: NestedLeaf)

/** A suffix on both levels. */
data class SuffixedBoth(val sku: String, @get:JsonUnwrapped(suffix = "_o") val middle: SuffixedMiddle)

data class PlainMiddle(val floor: String, @get:JsonUnwrapped val site: NestedLeaf)

/** A prefix outside alone. */
data class PrefixedOutside(val sku: String, @get:JsonUnwrapped(prefix = "o_") val middle: PlainMiddle)

/** A prefix inside alone, which reads back. */
data class PrefixedInside(val sku: String, @get:JsonUnwrapped val middle: PrefixedMiddle)

data class NestedState(val sku: String)

/**
 * An unwrapped member with a prefix or a suffix whose type unwraps a member of its own (#7439): Wow's JSON writes the
 * inner member's properties without the outer prefix or suffix and reads them with it, so the value does not read back,
 * as a state or an event (Wow's state mapper) nor as a command's body (its strict reader); the generation refuses it.
 * A prefix inside alone reads back, and is generated.
 */
class NestedUnwrappingTest {
    private val leaf = NestedLeaf("Main", "100")
    private val commandReader = JsonReadFailures(WowJson.mapper).requestReader
        .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    private fun complete(fragment: Manifest): Manifest = SchemaIntrospector(javaClass.classLoader).complete(fragment)

    /** [value] as Wow writes it, and whether a state, an event and a command's body read it back. */
    private fun readsBack(value: Any): Pair<Boolean, Boolean> {
        val written = StateJson.mapper.writeValueAsString(value)
        val stored = runCatching { StateJson.mapper.readValue(written, value.javaClass) == value }.getOrDefault(false)
        val sent = runCatching { commandReader.forType(value.javaClass).readValue<Any>(written) == value }
            .getOrDefault(false)
        return stored to sent
    }

    @Test
    fun `a value with a prefix or suffix around an unwrapped member does not read back, one inside alone does`() {
        StateJson.mapper.writeValueAsString(PrefixedBoth("s", PrefixedMiddle("3", leaf))).assert()
            .isEqualTo("""{"sku":"s","o_floor":"3","s_street":"Main","s_zip":"100"}""")
        readsBack(PrefixedBoth("s", PrefixedMiddle("3", leaf))).assert().isEqualTo(false to false)
        readsBack(SuffixedBoth("s", SuffixedMiddle("3", leaf))).assert().isEqualTo(false to false)
        readsBack(PrefixedOutside("s", PlainMiddle("3", leaf))).assert().isEqualTo(false to false)
        readsBack(PrefixedInside("s", PrefixedMiddle("3", leaf))).assert().isEqualTo(true to true)
    }

    @Test
    fun `a state of one fails the generation, naming the member and the one its type unwraps`() {
        assertThrows<IllegalStateException> { complete(stateFragment(PrefixedBoth::class.java)) }.message.assert()
            .contains(
                "${PrefixedBoth::class.java.name}.middle (${PrefixedBoth::class.java.name}#middle unwraps " +
                    "${PrefixedMiddle::class.java.name}#site)",
                "Put the prefix or suffix on the inner member alone",
            )
    }

    @Test
    fun `an event or a command of one fails the generation`() {
        val fragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "plan",
                            state = StateManifest(schemaRef(NestedState::class.java.name)),
                            events = listOf(EventManifest("Moved", schema = schemaRef(SuffixedBoth::class.java.name))),
                            commands = listOf(
                                CommandManifest("Move", schema = schemaRef(PrefixedOutside::class.java.name))
                            ),
                        ),
                    ),
                ),
            ),
        )
        assertThrows<IllegalStateException> { complete(fragment) }.message.assert()
            .contains(
                "${SuffixedBoth::class.java.name}#middle unwraps",
                "${PrefixedOutside::class.java.name}#middle unwraps"
            )
    }

    @Test
    fun `a prefix inside alone is generated`() {
        complete(stateFragment(PrefixedInside::class.java)).defs.keys.assert().contains("shop.plan")
    }

    /** A fragment of a state of nothing unwrapped and a service route of [request] and [response], by their classes. */
    private fun routed(request: Class<*>? = null, response: Class<*>? = null): Manifest {
        val route = ServiceRouteManifest(
            name = "move",
            route = RouteManifest("POST", "/shop/moves"),
            request = request?.let { mapOf("\$ref" to schemaRef(it.name)) },
            response = response?.let { mapOf("\$ref" to schemaRef(it.name)) },
        )
        return stateFragment(NestedState::class.java).let { manifest ->
            manifest.copyWith(contexts = manifest.contexts.map { it.copyWith(routes = listOf(route)) })
        }
    }

    /** The names [schema] and each of its `allOf` parts list as properties. */
    private fun declared(schema: Map<*, *>): Set<String> =
        (schema["properties"] as? Map<*, *>).orEmpty().keys.map { it as String }.toSet() +
            (schema["allOf"] as? List<*>).orEmpty().flatMap { declared(it as Map<*, *>) }

    @Test
    fun `what Wow writes of one is not what its schema describes, which is what it reads`() {
        // Described as a route's request, which Wow's JSON reads by those names.
        val described =
            declared(
                SchemaIntrospectorFixtures.defOf(
                    complete(routed(request = PrefixedBoth::class.java)),
                    PrefixedBoth::class.java
                )
            )
        described.assert().containsExactlyInAnyOrder("sku", "o_floor", "o_s_street", "o_s_zip")
        val value = PrefixedBoth("s", PrefixedMiddle("3", leaf))
        val written = WowJson.mapper.readTree(StateJson.mapper.writeValueAsString(value)).propertyNames().toSet()
        written.assert().containsExactlyInAnyOrder("sku", "o_floor", "s_street", "s_zip")
    }

    @Test
    fun `a route's response of one fails the generation, its request does not`() {
        assertThrows<IllegalStateException> {
            complete(routed(request = PrefixedOutside::class.java, response = PrefixedBoth::class.java))
        }.message.assert()
            .contains("${PrefixedBoth::class.java.name}#middle unwraps")
            .doesNotContain("${PrefixedOutside::class.java.name}#middle unwraps")
    }
}
