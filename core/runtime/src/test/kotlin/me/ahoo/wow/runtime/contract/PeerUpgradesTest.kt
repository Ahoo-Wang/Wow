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
import me.ahoo.wow.api.subscribe.PublishedEvent
import me.ahoo.wow.kernel.AggregateOwnFailure
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.EventUpgrade
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.PeerUpgradeException
import me.ahoo.wow.kernel.PeerUpgrades
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.state.StateEventPayload
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/**
 * A typed handler reads another context's published records of an earlier revision through the upgrades the event
 * class carries on itself (#7644): from the chain's floor on, on a copy of the record, refused below it.
 */
class PeerUpgradesTest {
    /** At revision 3: revision 1 had `cents`, revision 2 `amount` alone, revision 3 adds `currency`. */
    data class Paid(val amount: Int, val currency: String)

    private val json = JsonMapper.builder().build()
    private val codec = EventCodec()

    /** Revision 1 to 2, in place, as an upgrade usually changes the `ObjectNode` it is given. */
    private val fromCents = EventUpgrade { node ->
        (node as ObjectNode).apply { put("amount", get("cents").asInt() / 100).remove("cents") }
    }
    private val withCurrency = EventUpgrade { node -> (node as ObjectNode).put("currency", "CNY") }

    private val events = PeerEvents(
        listOf(
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        "payment",
                        aggregates = listOf(
                            AggregateManifest(
                                name = "payment",
                                state = StateManifest(Manifest.schemaRef("payment.payment")),
                                events = listOf(
                                    EventManifest(
                                        "Paid",
                                        revision = 3,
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
            ),
        ),
    )

    private val chain =
        mapOf<Class<*>, PeerUpgrades>(
            Paid::class.java to PeerUpgrades(Paid::class.java, 3, mapOf(1 to fromCents, 2 to withCurrency))
        )

    private fun payload(revision: Int, body: String) = StateEventPayload.of(PAID, revision, json.readTree(body))

    @Test
    fun `a record of an earlier revision should be upgraded and read as the class, its own tree untouched`() {
        val first = payload(1, """{"cents":300}""")
        val second = payload(2, """{"amount":4}""")
        val current = payload(3, """{"amount":5,"currency":"USD"}""")
        val records = listOf(first, second, current)
        events.requireRevisions(PAYMENT, records, Paid::class.java, chain)
        // A commit may hold several revisions: each is read from its own.
        events.decode(PAYMENT, records, codec, chain).assert()
            .containsExactly(Paid(3, "CNY"), Paid(4, "CNY"), Paid(5, "USD"))
        // Every subscription reads the same record, and again on each retry: the upgrade ran on a copy.
        first.body.toString().assert().isEqualTo("""{"cents":300}""")
        events.decode(PAYMENT, listOf(first), codec, chain).single().assert().isEqualTo(Paid(3, "CNY"))
        // A handler without the chain, the whole stream's among them, keeps it as it was published.
        events.decode(PAYMENT, listOf(first), codec).single().assert()
            .isEqualTo(PublishedEvent.of(PAID, 1, """{"cents":300}"""))
    }

    @Test
    fun `a record below the chain's floor should be refused, naming where the class reads from`() {
        // The upgrade from 1 stayed in the producer's domain module: the class reads revision 2 on.
        val partial =
            mapOf<Class<*>, PeerUpgrades>(
                Paid::class.java to PeerUpgrades(Paid::class.java, 3, mapOf(2 to withCurrency))
            )
        partial.getValue(Paid::class.java).floor.assert().isEqualTo(2)
        events.requireRevisions(PAYMENT, listOf(payload(2, """{"amount":4}""")), Paid::class.java, partial)
        val refused = assertThrows<PeerRevisionException> {
            events.requireRevisions(PAYMENT, listOf(payload(1, """{"cents":300}""")), Paid::class.java, partial)
        }
        refused.readsFrom.assert().isEqualTo(2)
        refused.message.assert().contains("${Paid::class.java.name} reads revision 2 on")
            .contains("take a contract whose class carries an upgrade from revision 1")
        events.decode(PAYMENT, listOf(payload(1, """{"cents":300}""")), codec, partial).single().assert()
            .isInstanceOf(PublishedEvent::class.java)
        // With no chain at all, the class reads its contract's revision alone.
        assertThrows<PeerRevisionException> {
            events.requireRevisions(PAYMENT, listOf(payload(2, "{}")), Paid::class.java)
        }.readsFrom.assert().isEqualTo(3)
    }

    @Test
    fun `a chain that ends at another revision than the contract's should not read a record`() {
        // The class's jar and the contract's are not one release: the chain ends at 2, the contract declares 3.
        val other =
            mapOf<Class<*>, PeerUpgrades>(Paid::class.java to PeerUpgrades(Paid::class.java, 2, mapOf(1 to fromCents)))
        assertThrows<PeerRevisionException> {
            events.requireRevisions(PAYMENT, listOf(payload(1, """{"cents":300}""")), Paid::class.java, other)
        }.readsFrom.assert().isEqualTo(3)
        events.decode(PAYMENT, listOf(payload(1, """{"cents":300}""")), codec, other).single().assert()
            .isInstanceOf(PublishedEvent::class.java)
    }

    @Test
    fun `an upgrade that throws should fail the read naming the class and the revision, not the value`() {
        val throwing = mapOf<Class<*>, PeerUpgrades>(
            Paid::class.java to PeerUpgrades(
                Paid::class.java,
                3,
                mapOf(1 to EventUpgrade { error("secret-value") }, 2 to withCurrency),
            ),
        )
        val failure = assertThrows<PeerUpgradeException> {
            events.decode(PAYMENT, listOf(payload(1, """{"cents":300}""")), codec, throwing)
        }
        failure.from.assert().isEqualTo(1)
        failure.name.assert().isEqualTo(PAID)
        failure.message.assert().contains(PAID).contains(Paid::class.java.name).contains("from revision 1")
            .contains(IllegalStateException::class.java.name).doesNotContain("secret-value")
        // The log keeps what the upgrade threw; the parked reason names the event, the revision and the class alone.
        failure.cause!!.message.assert().isEqualTo("secret-value")
        (failure is AggregateOwnFailure).assert().isTrue()
        FailureReasons.DEFAULT.reasonOf(failure).assert()
            .contains(
                "event '$PAID' its upgrade from revision 1 which the class 'Paid' carries threw fix it in the " +
                    "producers api take it then retry",
            )
            .doesNotContain("secret-value")
    }

    /** A chain whose upgrade from 1 throws [error]. */
    private fun throwing(error: Throwable) = PeerUpgrades(Paid::class.java, 2, mapOf(1 to EventUpgrade { throw error }))

    @Test
    fun `an upgrade that does not link, overflows its stack or is not written should fail the read, not the node`() {
        // An api jar whose upgrade function went fails the read the same way, not the node.
        assertThrows<PeerUpgradeException> { throwing(NoSuchMethodError("f")).upgrade(json.readTree("{}"), 1) }
            .name.assert().isEqualTo(Paid::class.java.name)
        assertThrows<PeerUpgradeException> { throwing(StackOverflowError()).upgrade(json.readTree("{}"), 1, PAID) }
        assertThrows<PeerUpgradeException> { throwing(NotImplementedError()).upgrade(json.readTree("{}"), 1, PAID) }
        // The JVM's own failures are the node's: they are not taken for the record's.
        assertThrows<OutOfMemoryError> { throwing(OutOfMemoryError("test")).upgrade(json.readTree("{}"), 1, PAID) }
    }

    @Test
    fun `a chain's floor is the start of its last run of upgrades`() {
        PeerUpgrades(Paid::class.java, 3, emptyMap()).floor.assert().isEqualTo(3)
        PeerUpgrades(Paid::class.java, 3, mapOf(1 to fromCents)).floor.assert().isEqualTo(3)
        PeerUpgrades(Paid::class.java, 3, mapOf(1 to fromCents, 2 to withCurrency)).floor.assert().isEqualTo(1)
        PeerUpgrades(Paid::class.java, 3, mapOf(1 to fromCents)).reads(2, 3).assert().isFalse()
        assertThrows<IllegalArgumentException> { PeerUpgrades(Paid::class.java, 2, mapOf(2 to withCurrency)) }
        assertThrows<IllegalArgumentException> { PeerUpgrades(Paid::class.java, 0, emptyMap()) }
        PeerUpgrades(Paid::class.java, 3, mapOf(2 to withCurrency)).toString().assert()
            .isEqualTo("PeerUpgrades(${Paid::class.java.name}, revision=3, from=[2])")
    }

    private companion object {
        val PAYMENT = AggregateType("payment", "payment")
        const val PAID = "payment.payment.Paid"
    }
}
