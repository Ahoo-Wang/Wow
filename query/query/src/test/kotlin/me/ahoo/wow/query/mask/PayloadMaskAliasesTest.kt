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

package me.ahoo.wow.query.mask

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/**
 * A payload's mask reads what masks it, never the query model's own facts (#7577): an alias (`x-wow-alias`, a full
 * query path written on its class's property) and a deprecation decide what a query may name, and a mask names
 * nothing. So an alias on a class a state or an event holds at two places, under a map's values, or that names no
 * query path, and a deprecated property under a map's values, which a query model refuses, leave the payload's mask
 * (`PayloadMasks`: a state, an event, a command) built and applied as its schema says. A state read through the query
 * engine is masked by its snapshot model instead, which still refuses them; the build refuses such an alias first.
 */
class PayloadMaskAliasesTest {
    private val sensitivePhone = mapOf(
        "type" to "string",
        "x-wow-sensitive" to mapOf("level" to "display"),
        "x-wow-mask" to mapOf("keepPrefix" to 3, "keepSuffix" to 4),
    )

    private fun aliased(vararg aliases: String) = mapOf("type" to "string", "x-wow-alias" to aliases.toList())

    private val address = mapOf(
        "type" to "object",
        "properties" to mapOf("city" to aliased("state.shipping.town", "state.old town"), "phone" to sensitivePhone),
    )

    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = ManifestFixtures.ORDER.context,
                aggregates = listOf(
                    AggregateManifest(
                        name = ManifestFixtures.ORDER.name,
                        state = StateManifest(Manifest.schemaRef("State")),
                        events = listOf(EventManifest("Moved", schema = Manifest.schemaRef("Moved"))),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "Address" to address,
            "State" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "shipping" to Manifest.refSchema("Address"),
                    "billing" to Manifest.refSchema("Address"),
                    "book" to mapOf("type" to "object", "additionalProperties" to Manifest.refSchema("Address")),
                    "name" to aliased("state.name", "state.shipping.city"),
                ),
            ),
            "Moved" to mapOf(
                "type" to "object",
                "properties" to mapOf("from" to Manifest.refSchema("Address"), "to" to Manifest.refSchema("Address")),
            ),
        ),
    )

    private fun tree(json: String) = WowJson.mapper.readTree(json)

    @Test
    fun `a state whose aliases a query model refuses is masked as its schema says`() {
        val place = """{"city":"x","phone":"13812345678"}"""
        val masked = PayloadMasks(manifest, ManifestFixtures.STRATEGIES).state(
            ManifestFixtures.ORDER,
            tree("""{"shipping":$place,"billing":$place,"book":{"home":$place},"name":"n"}"""),
        )
        listOf(masked["shipping"], masked["billing"], masked["book"]["home"]).forEach { address ->
            address["phone"].asString().assert().isEqualTo("138****5678")
            address["city"].asString().assert().isEqualTo("x")
        }
        masked["name"].asString().assert().isEqualTo("n")
    }

    @Test
    fun `a deprecated property under a map's values, which a query model refuses, is masked as its schema says`() {
        val entry = mapOf(
            "type" to "object",
            "properties" to mapOf("memo" to mapOf("type" to "string", "deprecated" to true), "phone" to sensitivePhone),
        )
        val ledger = mapOf(
            "type" to "object",
            "properties" to mapOf("entries" to mapOf("type" to "object", "additionalProperties" to entry)),
        )
        val manifest = ManifestFixtures.manifest(mapOf("Ledger" to ledger), "Ledger")
        val masked = PayloadMasks(manifest, ManifestFixtures.STRATEGIES)
            .state(ManifestFixtures.ORDER, tree("""{"entries":{"a":{"memo":"m","phone":"13812345678"}}}"""))
        masked["entries"]["a"]["phone"].asString().assert().isEqualTo("138****5678")
        masked["entries"]["a"]["memo"].asString().assert().isEqualTo("m")
    }

    @Test
    fun `an event whose aliases a query model refuses is masked as its schema says`() {
        val place = """{"city":"x","phone":"13812345678"}"""
        val masked = PayloadMasks(manifest, ManifestFixtures.STRATEGIES)
            .event(ManifestFixtures.ORDER, "Moved", 1, tree("""{"from":$place,"to":$place}"""))
        masked["from"]["phone"].asString().assert().isEqualTo("138****5678")
        masked["to"]["phone"].asString().assert().isEqualTo("138****5678")
    }
}
