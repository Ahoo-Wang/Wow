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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.subscribe.PublishedEvent
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.spi.state.StateEventPayload
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * DX-1c: another context's published events decoded into its api classes at the contract's revision, under their
 * current names and their former ones, each a name of its own aggregate's stream (#7567).
 */
class PeerEventsTest {
    data class Paid(val amount: Int)

    data class Charged(val cents: Int)

    private val json = JsonMapper.builder().build()
    private val codec = EventCodec()

    private val payment = ContextManifest(
        "payment",
        aggregates = listOf(
            AggregateManifest(
                name = "payment",
                state = StateManifest(Manifest.schemaRef("payment.payment")),
                events = listOf(
                    EventManifest("Paid", revision = 2, schema = Manifest.schemaRef("payment.payment.Paid")),
                    EventManifest("Refunded", schema = Manifest.schemaRef("payment.payment.Refunded")),
                ),
            ),
        ),
    )

    private val paymentDefs: Map<String, Any?> = mapOf(
        "payment.payment" to mapOf("type" to "object", CLASS_KEYWORD to "sample.PaymentState"),
        "payment.payment.Paid" to mapOf("type" to "object", CLASS_KEYWORD to Paid::class.java.name),
        "payment.payment.Refunded" to mapOf("type" to "object", CLASS_KEYWORD to "sample.NotOnTheClassPath"),
    )

    private fun manifest(context: ContextManifest, defs: Map<String, Any?> = paymentDefs) =
        Manifest(contexts = listOf(context), defs = defs)

    private val events = PeerEvents(listOf(manifest(payment)))

    private fun payload(name: String, revision: Int, body: String) =
        StateEventPayload.of(name, revision, json.readTree(body))

    /** [context] with each event of its aggregates given the former names [aliases] lists for it. */
    private fun ContextManifest.withAliases(vararg aliases: Pair<String, List<String>>): ContextManifest = copyWith(
        aggregates = this.aggregates.map { aggregate ->
            aggregate.copyWith(
                events = aggregate.events.map { event ->
                    aliases.toMap()[event.name]?.let { event.copyWith(aliases = it) } ?: event
                },
            )
        },
    )

    @Test
    fun `an event of the contract's revision should be its api class, any other a PublishedEvent`() {
        val decoded = events.decode(
            PAYMENT,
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
        PeerEvents.NONE.decode(PAYMENT, listOf(payload("payment.payment.Paid", 2, "{}")), codec).single().assert()
            .isInstanceOf(PublishedEvent::class.java)
    }

    @Test
    fun `an event under a former name should be the renamed event's class, at the contract's revision alone`() {
        // Paid was Settled; it also keeps Charged, a full name of the aggregate it was under before, and legacy.Paid,
        // a value with one dot, which is taken as written, as a full name (`ManifestMerger`'s rule of a former name).
        val renamed = PeerEvents(
            listOf(manifest(payment.withAliases("Paid" to listOf("Settled", "billing.charge.Charged", "legacy.Paid")))),
        )
        val decoded = renamed.decode(
            PAYMENT,
            listOf(
                payload("payment.payment.Settled", 2, """{"amount":3}"""),
                payload("billing.charge.Charged", 2, """{"amount":4}"""),
                payload("payment.payment.Paid", 2, """{"amount":5}"""),
                payload("legacy.Paid", 2, """{"amount":6}"""),
                payload("payment.payment.Settled", 1, """{"cents":300}"""),
            ),
            codec,
        )
        decoded.take(4).assert().containsExactly(Paid(3), Paid(4), Paid(5), Paid(6))
        // A former name of another revision is no more the class than the current name of another revision is: the
        // consumer upgrades no peer's event. It stays as it was published, its name and revision.
        decoded[4].assert().isEqualTo(PublishedEvent.of("payment.payment.Settled", 1, """{"cents":300}"""))
        // A full former name is not prefixed as a simple one is, nor a one-dot one taken as simple.
        renamed.decode(
            PAYMENT,
            listOf(
                payload("payment.payment.billing.charge.Charged", 2, "{}"),
                payload("payment.payment.legacy.Paid", 2, "{}"),
            ),
            codec,
        ).forEach { it.assert().isInstanceOf(PublishedEvent::class.java) }
    }

    @Test
    fun `a former name whose class is not on the class path should stay as it was published`() {
        val renamed = PeerEvents(listOf(manifest(payment.withAliases("Refunded" to listOf("Returned")))))
        renamed.decode(PAYMENT, listOf(payload("payment.payment.Returned", 1, """{"a":1}""")), codec).single()
            .assert().isEqualTo(PublishedEvent.of("payment.payment.Returned", 1, """{"a":1}"""))
    }

    @Test
    fun `a former name should be one of its own aggregate's stream alone`() {
        // Billing's Charged took over a name payment still declares, and both took over legacy.ledger.Entry.
        val billing = ContextManifest(
            "billing",
            aggregates = listOf(
                AggregateManifest(
                    name = "charge",
                    state = StateManifest(Manifest.schemaRef("billing.charge")),
                    events = listOf(
                        EventManifest(
                            name = "Charged",
                            aliases = listOf("payment.payment.Paid", "legacy.ledger.Entry"),
                            schema = Manifest.schemaRef("billing.charge.Charged"),
                        ),
                    ),
                ),
            ),
        )
        val billingDefs = mapOf(
            "billing.charge" to mapOf("type" to "object", CLASS_KEYWORD to "sample.ChargeState"),
            "billing.charge.Charged" to mapOf("type" to "object", CLASS_KEYWORD to Charged::class.java.name),
        )
        val both = PeerEvents(
            listOf(
                manifest(payment.withAliases("Paid" to listOf("legacy.ledger.Entry"))),
                manifest(billing, billingDefs),
            ),
        )
        fun on(type: AggregateType, name: String, body: String) =
            both.decode(type, listOf(payload(name, if (type == PAYMENT) 2 else 1, body)), codec).single()

        // Each stream reads a name as its own aggregate's event.
        on(PAYMENT, "payment.payment.Paid", """{"amount":1}""").assert().isEqualTo(Paid(1))
        on(CHARGE, "payment.payment.Paid", """{"cents":2}""").assert().isEqualTo(Charged(2))
        on(PAYMENT, "legacy.ledger.Entry", """{"amount":3}""").assert().isEqualTo(Paid(3))
        on(CHARGE, "legacy.ledger.Entry", """{"cents":4}""").assert().isEqualTo(Charged(4))
        // A name billing no longer declares, on its own stream, is no event of billing's contract.
        on(CHARGE, "billing.charge.Paid", "{}").assert().isInstanceOf(PublishedEvent::class.java)
        // A stream of an aggregate no contract declares reads no name as an event.
        both.decode(AggregateType("ledger", "entry"), listOf(payload("legacy.ledger.Entry", 1, "{}")), codec).single()
            .assert().isInstanceOf(PublishedEvent::class.java)
    }

    @Test
    fun `a revision the contract does not declare should refuse a commit only to a handler of that event`() {
        val newer = listOf(payload("payment.payment.Paid", 3, "{}"))
        assertThrows<PeerRevisionException> { events.requireRevisions(PAYMENT, newer, Paid::class.java) }
            .assert().matches { it.found == 3 && it.declared == 2 && it.newer }
        assertThrows<PeerRevisionException> {
            events.requireRevisions(PAYMENT, listOf(payload("payment.payment.Paid", 1, "{}")), Any::class.java)
        }.newer.assert().isFalse()
        // The contract's revision, a handler of another event or of the whole stream, a class not on the class path,
        // a name the contract does not know and an aggregate no contract declares refuse nothing.
        events.requireRevisions(PAYMENT, listOf(payload("payment.payment.Paid", 2, "{}")), Paid::class.java)
        events.requireRevisions(PAYMENT, newer, Charged::class.java)
        events.requireRevisions(PAYMENT, newer, null)
        events.requireRevisions(PAYMENT, listOf(payload("payment.payment.Refunded", 2, "{}")), Any::class.java)
        events.requireRevisions(PAYMENT, listOf(payload("payment.payment.Unknown", 2, "{}")), Any::class.java)
        events.requireRevisions(CHARGE, newer, Any::class.java)
    }

    @Test
    fun `a payload its class does not decode should fail the handling`() {
        assertThrownBy<Exception> {
            events.decode(PAYMENT, listOf(payload("payment.payment.Paid", 2, """{"amount":"many"}""")), codec)
        }
    }

    @Test
    fun `a published event should have value semantics`() {
        val event = PublishedEvent.of("a.b.C", 1, "{}")
        event.assert().isEqualTo(PublishedEvent.of("a.b.C", 1, "{}"))
        event.hashCode().assert().isEqualTo(PublishedEvent.of("a.b.C", 1, "{}").hashCode())
        event.assert().isNotEqualTo(PublishedEvent.of("a.b.C", 2, "{}"))
        event.toString().assert().isEqualTo("PublishedEvent(name=a.b.C, revision=1)")
        assertThrownBy<IllegalArgumentException> { PublishedEvent.of(" ", 1, "{}") }
        assertThrownBy<IllegalArgumentException> { PublishedEvent.of("a.b.C", 0, "{}") }
    }

    @Test
    fun `a missing event class is looked up once across decode and requireRevisions`() {
        val loader = CountingClassLoader(PeerEventsTest::class.java.classLoader)
        val cached = PeerEvents(listOf(manifest(payment)), loader)
        val missing = payload("payment.payment.Refunded", 1, "{}")
        repeat(3) {
            cached.decode(PAYMENT, listOf(missing), codec).single().assert()
                .isEqualTo(PublishedEvent.of("payment.payment.Refunded", 1, "{}"))
        }
        repeat(2) {
            cached.requireRevisions(PAYMENT, listOf(payload("payment.payment.Refunded", 2, "{}")), Any::class.java)
        }
        loader.count("sample.NotOnTheClassPath").assert().isEqualTo(1)
    }

    @Test
    fun `an event class that fails to link is cached as absent and looked up once`() {
        val brokenName = "sample.BrokenEventLinkage"
        val brokenContext = ContextManifest(
            "payment",
            aggregates = listOf(
                AggregateManifest(
                    name = "payment",
                    state = StateManifest(Manifest.schemaRef("payment.payment")),
                    events = listOf(EventManifest("Broken", schema = Manifest.schemaRef("payment.payment.Broken"))),
                ),
            ),
        )
        val brokenDefs = mapOf(
            "payment.payment" to mapOf("type" to "object", CLASS_KEYWORD to "sample.PaymentState"),
            "payment.payment.Broken" to mapOf("type" to "object", CLASS_KEYWORD to brokenName),
        )
        val loader = CountingClassLoader(PeerEventsTest::class.java.classLoader, broken = setOf(brokenName))
        val cached = PeerEvents(listOf(manifest(brokenContext, brokenDefs)), loader)
        val event = payload("payment.payment.Broken", 1, "{}")
        repeat(2) {
            cached.decode(PAYMENT, listOf(event), codec).single().assert()
                .isEqualTo(PublishedEvent.of("payment.payment.Broken", 1, "{}"))
        }
        cached.requireRevisions(PAYMENT, listOf(payload("payment.payment.Broken", 2, "{}")), Any::class.java)
        loader.count(brokenName).assert().isEqualTo(1)
    }

    @Test
    fun `a present event class is looked up once across decode and requireRevisions`() {
        val loader = CountingClassLoader(PeerEventsTest::class.java.classLoader)
        val cached = PeerEvents(listOf(manifest(payment)), loader)
        repeat(2) {
            cached.decode(PAYMENT, listOf(payload("payment.payment.Paid", 2, """{"amount":3}""")), codec)
                .single().assert().isEqualTo(Paid(3))
        }
        cached.requireRevisions(PAYMENT, listOf(payload("payment.payment.Paid", 2, "{}")), Paid::class.java)
        loader.count(Paid::class.java.name).assert().isEqualTo(1)
    }

    private class CountingClassLoader(
        parent: ClassLoader,
        private val broken: Set<String> = emptySet(),
    ) : ClassLoader(parent) {
        private val counts = ConcurrentHashMap<String, AtomicInteger>()

        fun count(binary: String): Int = counts[binary]?.get() ?: 0

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            counts.computeIfAbsent(name) { AtomicInteger() }.incrementAndGet()
            if (name in broken) {
                throw NoClassDefFoundError(name)
            }
            return super.loadClass(name, resolve)
        }
    }

    private companion object {
        val PAYMENT = AggregateType("payment", "payment")
        val CHARGE = AggregateType("billing", "charge")
    }
}
