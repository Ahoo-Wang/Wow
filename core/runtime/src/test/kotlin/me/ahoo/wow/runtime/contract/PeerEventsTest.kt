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

package me.ahoo.wow.runtime.contract

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.subscribe.PublishedEvent
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ContractException
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.spi.state.StateEventPayload
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper

/**
 * DX-1c: another context's published events decoded into its api classes at the contract's revision, under their
 * current names and their former ones (#7567).
 */
class PeerEventsTest {
    data class Paid(val amount: Int)

    private val json = JsonMapper.builder().build()
    private val codec = EventCodec()

    private val payment = ContextManifest(
        "payment",
        aggregates = listOf(
            AggregateManifest(
                name = "payment",
                state = StateManifest(Manifest.schemaRef("sample.PaymentState")),
                events = listOf(
                    EventManifest("Paid", revision = 2, schema = Manifest.schemaRef(Paid::class.java.name)),
                    EventManifest("Refunded", schema = Manifest.schemaRef("sample.NotOnTheClassPath")),
                ),
            ),
        ),
    )

    private val events = PeerEvents(listOf(payment))

    private fun payload(name: String, revision: Int, body: String) =
        StateEventPayload.of(name, revision, json.readTree(body))

    @Test
    fun `an event of the contract's revision should be its api class, any other a PublishedEvent`() {
        val decoded = events.decode(
            listOf(
                payload("payment.payment.Paid", 2, """{"amount":3}"""),
                payload("payment.payment.Paid", 1, """{"cents":300}"""),
                payload("payment.payment.Refunded", 1, """{}"""),
                payload("payment.payment.Unknown", 1, """{"a":1}"""),
                "already decoded",
            ),
            codec,
        )
        decoded[0].assert().isEqualTo(Paid(3))
        // Another revision than the api's is not its class.
        decoded[1].assert().isEqualTo(PublishedEvent.of("payment.payment.Paid", 1, """{"cents":300}"""))
        // No class on the class path, or no event the contract declares.
        decoded[2].assert().isEqualTo(PublishedEvent.of("payment.payment.Refunded", 1, "{}"))
        decoded[3].assert().isEqualTo(PublishedEvent.of("payment.payment.Unknown", 1, """{"a":1}"""))
        decoded[4].assert().isEqualTo("already decoded")
        PeerEvents.NONE.decode(listOf(payload("payment.payment.Paid", 2, "{}")), codec).single().assert()
            .isInstanceOf(PublishedEvent::class.java)
    }

    @Test
    fun `an event under a former name should be the renamed event's class, at the contract's revision alone`() {
        // Paid was Settled in this aggregate, and Charged in another one it moved from (#7567).
        val renamed = PeerEvents(
            listOf(
                payment.copyWith(
                    aggregates = payment.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            events = aggregate.events.map {
                                if (it.name != "Paid") return@map it
                                it.copyWith(aliases = listOf("Settled", "billing.charge.Charged"))
                            },
                        )
                    },
                ),
            ),
        )
        val decoded = renamed.decode(
            listOf(
                payload("payment.payment.Settled", 2, """{"amount":3}"""),
                payload("billing.charge.Charged", 2, """{"amount":4}"""),
                payload("payment.payment.Paid", 2, """{"amount":5}"""),
                payload("payment.payment.Settled", 1, """{"cents":300}"""),
            ),
            codec,
        )
        decoded[0].assert().isEqualTo(Paid(3))
        decoded[1].assert().isEqualTo(Paid(4))
        decoded[2].assert().isEqualTo(Paid(5))
        // A former name of another revision is no more the class than the current name of another revision is: the
        // consumer upgrades no peer's event. It stays as it was published, its name and revision.
        decoded[3].assert().isEqualTo(PublishedEvent.of("payment.payment.Settled", 1, """{"cents":300}"""))
    }

    @Test
    fun `two events claiming one name should refuse the contracts that hold them`() {
        fun contract(source: String, context: ContextManifest) =
            ManifestFragment(source, Manifest(contexts = listOf(context)))
        fun aggregate(name: String, vararg events: EventManifest) =
            AggregateManifest(name, state = StateManifest(Manifest.schemaRef("sample.State")), events = events.toList())
        fun event(name: String, aliases: List<String>) =
            EventManifest(name = name, aliases = aliases, schema = Manifest.schemaRef("sample.$name"))
        // Paid keeps Settled as a former name, which another event of its aggregate still has as its name.
        val claimed = contract(
            "payment-api.jar!/META-INF/wow/contract.json",
            ContextManifest(
                "payment",
                aggregates = listOf(
                    aggregate("payment", event("Paid", listOf("Settled")), event("Settled", emptyList())),
                    // Two events of one aggregate keep one former name, the second by its full name.
                    aggregate(
                        "refund",
                        event("Refunded", listOf("Returned")),
                        event("Voided", listOf("payment.refund.Returned")),
                    ),
                ),
            ),
        )
        // A full former name claims an event another contract's context still declares.
        val moved = contract(
            "billing-api.jar!/META-INF/wow/contract.json",
            ContextManifest(
                "billing",
                aggregates = listOf(aggregate("charge", event("Charged", listOf("payment.payment.Paid")))),
            ),
        )
        assertThrows<ContractException> { ContractDirectory(Manifest(), listOf(claimed, moved)) }.problems.assert()
            .containsExactlyInAnyOrder(
                "event name payment.payment.Settled is claimed by payment.payment.Paid and payment.payment.Settled " +
                    "(payment-api.jar!/META-INF/wow/contract.json and payment-api.jar!/META-INF/wow/contract.json): " +
                    "a record published under it cannot be read as one event",
                "event name payment.refund.Returned is claimed by payment.refund.Refunded and payment.refund.Voided " +
                    "(payment-api.jar!/META-INF/wow/contract.json and payment-api.jar!/META-INF/wow/contract.json): " +
                    "a record published under it cannot be read as one event",
                "event name payment.payment.Paid is claimed by payment.payment.Paid and billing.charge.Charged " +
                    "(payment-api.jar!/META-INF/wow/contract.json and billing-api.jar!/META-INF/wow/contract.json): " +
                    "a record published under it cannot be read as one event",
            )
        // One event that lists a former name by its simple and its full name claims it once.
        val once = contract(
            "payment-api.jar!/META-INF/wow/contract.json",
            ContextManifest(
                "payment",
                aggregates = listOf(aggregate("payment", event("Paid", listOf("Settled", "payment.payment.Settled")))),
            ),
        )
        ContractDirectory(Manifest(), listOf(once)).peers.single().assert().isEqualTo(once)
    }

    @Test
    fun `a payload its class does not decode should fail the handling`() {
        assertThrownBy<Exception> {
            events.decode(listOf(payload("payment.payment.Paid", 2, """{"amount":"many"}""")), codec)
        }
    }

    @Test
    fun `a published event should have value semantics`() {
        val event = PublishedEvent.of("a.b.C", 1, "{}")
        event.assert().isEqualTo(PublishedEvent.of("a.b.C", 1, "{}"))
        event.hashCode().assert().isEqualTo(PublishedEvent.of("a.b.C", 1, "{}").hashCode())
        event.assert().isNotEqualTo(PublishedEvent.of("a.b.C", 2, "{}"))
        event.toString().assert().isEqualTo("PublishedEvent(name=a.b.C, revision=1, body={})")
        assertThrownBy<IllegalArgumentException> { PublishedEvent.of(" ", 1, "{}") }
        assertThrownBy<IllegalArgumentException> { PublishedEvent.of("a.b.C", 0, "{}") }
    }
}
