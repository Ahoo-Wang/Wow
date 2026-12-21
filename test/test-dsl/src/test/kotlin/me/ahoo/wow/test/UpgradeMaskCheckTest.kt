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

package me.ahoo.wow.test

import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.subscribe.PublishedEvent
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventUpgrade
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/**
 * `expectUpgradesReadPublishedRecords` (#7644): an upgrade of an earlier revision reads the record the same way as it
 * is stored and as it is published, its `@Sensitive` values masked and its write-only values left out.
 */
class UpgradeMaskCheckTest {
    class CardState(val id: String)

    data class Register(val card: String)

    /** At revision 2: revision 1 had the card alone. */
    data class Registered(val card: String, val holder: String, val last4: String)

    private fun model(upgrade: EventUpgrade): AggregateModel<CardState> = aggregate("bank", "card") {
        initial { ref -> CardState(ref.id) }
        decide<Register>(Creation.ALLOWED) { _, body -> Decision.events(Registered(body.card, "x", "0000")) }
        evolve<Registered>("bank.card.Registered", revision = 2) { }
        upgrade<Registered>(1, upgrade)
    }

    private val manifest: JsonNode = JsonMapper.builder().build().readTree(
        """
        {
          "format": 1,
          "contexts": [
            {
              "name": "bank",
              "aggregates": [
                {
                  "name": "card",
                  "state": { "schema": "#/${'$'}defs/CardState" },
                  "events": [
                    { "name": "Registered", "revision": 2, "schema": "#/${'$'}defs/Registered" }
                  ]
                }
              ]
            }
          ],
          "${'$'}defs": {
            "CardState": {
              "type": "object",
              "properties": { "id": { "type": "string" } },
              "x-wow-class": "${CardState::class.java.name}"
            },
            "Registered": {
              "type": "object",
              "properties": {
                "card": { "type": "string", "x-wow-sensitive": { "level": "confidential" } },
                "holder": { "type": "string" },
                "pin": { "type": "string", "writeOnly": true },
                "last4": { "type": "string" }
              },
              "x-wow-class": "${Registered::class.java.name}"
            }
          }
        }
        """.trimIndent(),
    )

    private val record = PublishedEvent.of("bank.card.Registered", 1, """{"card":"4111222233334444","pin":"9"}""")

    @Test
    fun `an upgrade that reads nothing a publication takes out should pass`() {
        val upgrade = EventUpgrade { (it as ObjectNode).put("holder", "unknown").put("last4", "") }
        aggregateSpec(model(upgrade)) {
            schemas = ClassPathSchemas.of(manifest)
            expectUpgradesReadPublishedRecords(record)
        }
    }

    @Test
    fun `an upgrade that derives a value from a masked one should fail, naming the event and the revision`() {
        val upgrade = EventUpgrade { node ->
            val card = node.get("card")?.takeIf { it.isString }?.stringValue().orEmpty()
            (node as ObjectNode).put("holder", "unknown").put("last4", card.takeLast(4))
        }
        assertThrownBy<AssertionError> {
            aggregateSpec(model(upgrade)) {
                schemas = ClassPathSchemas.of(manifest)
                expectUpgradesReadPublishedRecords(record)
            }
        }.hasMessageContaining("The upgrades of bank.card.Registered read the record of revision 1 otherwise")
            .hasMessageContaining("last4")
    }

    @Test
    fun `an upgrade that reads a write-only value should fail`() {
        val upgrade = EventUpgrade { node ->
            val pin = node.get("pin")?.takeIf { it.isString }?.stringValue().orEmpty()
            (node as ObjectNode).put("holder", "pin-$pin").put("last4", "")
        }
        assertThrownBy<AssertionError> {
            aggregateSpec(model(upgrade)) {
                schemas = ClassPathSchemas.of(manifest)
                expectUpgradesReadPublishedRecords(record)
            }
        }.hasMessageContaining("holder")
    }

    @Test
    fun `a record of the current revision, or an event without a schema, should be refused`() {
        val upgrade = EventUpgrade { it }
        assertThrownBy<IllegalArgumentException> {
            aggregateSpec(model(upgrade)) {
                schemas = ClassPathSchemas.of(manifest)
                expectUpgradesReadPublishedRecords(PublishedEvent.of("bank.card.Registered", 5, "{}"))
            }
        }.hasMessageContaining("give a record of an earlier revision than 2, not of revision 5")
        assertThrownBy<IllegalArgumentException> {
            aggregateSpec(model(upgrade)) {
                schemas = ClassPathSchemas.of(manifest)
                expectUpgradesReadPublishedRecords(PublishedEvent.of("bank.card.Registered", 2, "{}"))
            }
        }.hasMessageContaining("not of revision 2")
        assertThrownBy<AssertionError> {
            aggregateSpec(model(upgrade)) {
                schemas = ClassPathSchemas.of()
                expectUpgradesReadPublishedRecords(record)
            }
        }.hasMessageContaining("has no schema in a Manifest on the class path")
    }
}
