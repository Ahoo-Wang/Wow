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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ContractException
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.state.StateEventPayload
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper
import java.io.File
import java.net.URLClassLoader

/**
 * The names a peer's events are read under (#7567): two events of one aggregate that claim one name, by their names or
 * former ones, are refused where the contracts are read, and when the events are built from contexts directly. A name
 * is a name of its own aggregate's stream, so events of two aggregates, of one contract or of two, never conflict.
 */
class PeerEventNamesTest {
    data class Paid(val amount: Int)

    private val json = JsonMapper.builder().build()

    private fun contract(source: String, context: ContextManifest) =
        ManifestFragment(source, Manifest(contexts = listOf(context)))

    private fun aggregate(name: String, vararg events: EventManifest) =
        AggregateManifest(name, state = StateManifest(Manifest.schemaRef("sample.State")), events = events.toList())

    private fun event(name: String, vararg aliases: String) =
        EventManifest(name = name, aliases = aliases.toList(), schema = Manifest.schemaRef("sample.$name"))

    /** Payment's Paid keeps Settled as a former name, which another event of its aggregate still has as its name. */
    private val claimed = ContextManifest(
        "payment",
        aggregates = listOf(
            aggregate("payment", event("Paid", "Settled"), event("Settled")),
            // Two events of one aggregate keep one former name, the second by its full name.
            aggregate("refund", event("Refunded", "Returned"), event("Voided", "payment.refund.Returned")),
        ),
    )

    private val problems = listOf(
        "events payment.payment.Paid and payment.payment.Settled of payment.payment both claim the name " +
            "payment.payment.Settled: a record of its stream under it cannot be read as one event",
        "events payment.refund.Refunded and payment.refund.Voided of payment.refund both claim the name " +
            "payment.refund.Returned: a record of its stream under it cannot be read as one event",
    )

    @Test
    fun `two events of one aggregate claiming one name should refuse the contract that holds them, the service's own too`() {
        val source = "payment-api.jar!/META-INF/wow/contract.json"
        assertThrows<ContractException> { ContractDirectory(Manifest(), listOf(contract(source, claimed))) }
            .problems.assert().containsExactlyInAnyOrder(*problems.map { "$source: $it" }.toTypedArray())
        // The service's own Manifest is read as a peer's contract is.
        assertThrows<ContractException> { ContractDirectory(Manifest(contexts = listOf(claimed))) }
            .problems.assert().containsExactlyInAnyOrder(
                *problems.map { "${ContractDirectory.LOCAL_SOURCE}: $it" }.toTypedArray(),
            )
    }

    @Test
    fun `events built from contexts directly should refuse the same, as those of the contracts are`() {
        assertThrows<IllegalArgumentException> {
            PeerEvents(
                listOf(Manifest(contexts = listOf(claimed)))
            )
        }.message.assert()
            .isEqualTo(problems.joinToString("; "))
    }

    @Test
    fun `a name two aggregates claim, or one event lists twice, should be no conflict`() {
        // Billing's Charged moved from payment with its history while payment still declares Paid, and both took
        // over legacy.ledger.Entry: each a name of its own aggregate's stream.
        val payment = contract(
            "payment-api.jar!/META-INF/wow/contract.json",
            ContextManifest("payment", aggregates = listOf(aggregate("payment", event("Paid", "legacy.ledger.Entry")))),
        )
        val billing = contract(
            "billing-api.jar!/META-INF/wow/contract.json",
            ContextManifest(
                "billing",
                aggregates = listOf(
                    aggregate("charge", event("Charged", "payment.payment.Paid", "legacy.ledger.Entry"))
                ),
            ),
        )
        // A former name listed by its simple and its full name is claimed once.
        val local = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(aggregate("cart", event("ItemPut", "ItemAdded", "shop.cart.ItemAdded"))),
                ),
            ),
        )
        val contracts = ContractDirectory(local, listOf(payment, billing))
        contracts.peers.assert().containsExactly(payment, billing)
        PeerEvents.of(contracts).assert().isNotNull()
    }

    @Test
    fun `a contract written as JSON and read from the class path should keep its events' former names`(
        @TempDir root: File,
    ) {
        val written = Manifest(
            contexts = listOf(
                ContextManifest(
                    "payment",
                    aggregates = listOf(
                        AggregateManifest(
                            "payment",
                            state = StateManifest(Manifest.schemaRef("payment.payment")),
                            events = listOf(
                                EventManifest(
                                    name = "Paid",
                                    aliases = listOf("Settled", "billing.charge.Charged"),
                                    schema = Manifest.schemaRef("payment.payment.Paid"),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            defs = mapOf(
                "payment.payment" to mapOf("type" to "object", CLASS_KEYWORD to "sample.PaymentState"),
                "payment.payment.Paid" to mapOf("type" to "object", CLASS_KEYWORD to Paid::class.java.name),
            ),
        )
        File(root, PeerContracts.RESOURCE).apply { parentFile.mkdirs() }
            .writeBytes(json.writeValueAsBytes(ManifestTree.write(written)))
        val loader = URLClassLoader(arrayOf(root.toURI().toURL()), PeerEventNamesTest::class.java.classLoader)
        val contracts = ContractDirectory.load(Manifest(service = ServiceInfo("consumer")), loader)
        val events = PeerEvents.of(contracts, loader)
        val type = AggregateType("payment", "payment")
        listOf("payment.payment.Settled", "billing.charge.Charged").forEach { name ->
            events.decode(type, listOf(StateEventPayload.of(name, 1, json.readTree("""{"amount":7}"""))), EventCodec())
                .single().assert().isEqualTo(Paid(7))
        }
    }
}
