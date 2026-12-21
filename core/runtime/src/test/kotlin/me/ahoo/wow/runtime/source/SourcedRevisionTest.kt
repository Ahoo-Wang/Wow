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

package me.ahoo.wow.runtime.source

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.subscribe.PublishedEvent
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.eachEvent
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.NODE_SERVICE
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.accountModel
import me.ahoo.wow.runtime.node.accountsManifest
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A typed handler of another context's event and a record of that event at a revision the handler's contract does
 * not declare (#7604): the handling fails, so the subscription parks the aggregate, naming the event, the revision
 * found and the contract's, as the service's own subscriptions do for a revision their model cannot read. It is
 * decided once a commit, before any call: a commit is handled whole or not at all. A handler of the whole `StateEvent`
 * takes every revision, the deliberate way to read any of them.
 */
class SourcedRevisionTest {
    /** The sales context's `Shipped` as its contract of release N declares it, at revision 1. */
    data class ShippedV1(val n: Int)

    /** The same event in release N+1, at revision 2. */
    data class ShippedV2(val n: Int, val carrier: String? = null)

    /** Another event of the sales order, at revision 1 in both releases. */
    data class Noted(val n: Int)

    private val topics = InMemoryTopics(2).also { it.create(TOPIC, 2) }
    private val channel = LoopbackClusterChannel()
    private val seen = CopyOnWriteArrayList<Any>()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    @AfterEach
    fun stop(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    /** A handler of each `Shipped` of a stream, called as the generated bindings call it ([eachEvent]). */
    private fun <E : Any> typed(type: Class<E>) = ProcessorBinding.project<Any?>(
        "Shipping",
        "onShipped",
        null,
        aggregates = listOf("sales.order"),
        eventType = type,
    ) { event, context -> eachEvent(event, type, context) { typed, _ -> seen += typed.event } }

    /** A handler of the whole stream: every event as its class or as a [PublishedEvent]. */
    private val whole =
        ProcessorBinding.project<Any?>("Shipping", "onShipped", null, aggregates = listOf("sales.order")) { event, _ ->
            seen.addAll(event.events)
        }

    private val manifest: Manifest = accountsManifest(BANK).let { manifest ->
        manifest.copyWith(
            contexts = manifest.contexts.map {
                it.copyWith(
                    subscriptions = listOf(
                        SubscriptionManifest(
                            name = "Shipping.onShipped",
                            kind = SubscriptionKind.PROJECTION,
                            source = SubscriptionSource("sales", listOf("order"), nullableState = true),
                            function = FunctionManifest(FunctionKind.PROJECT, BANK, "Shipping", "onShipped"),
                        ),
                    ),
                )
            },
        )
    }

    /** The sales contract the consumer holds: its `Shipped` at [revision], the class of that release. */
    private fun sales(revision: Int): ManifestFragment {
        val shippedClass = (if (revision == 1) ShippedV1::class.java else ShippedV2::class.java).name
        return ManifestFragment(
            "sales-api.jar!/META-INF/wow/contract.json",
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        "sales",
                        aggregates = listOf(
                            AggregateManifest(
                                "order",
                                state = StateManifest(Manifest.schemaRef("sales.order")),
                                events = listOf(
                                    EventManifest(
                                        name = "Shipped",
                                        revision = revision,
                                        schema = Manifest.schemaRef("sales.order.Shipped"),
                                    ),
                                    EventManifest(name = "Noted", schema = Manifest.schemaRef("sales.order.Noted")),
                                ),
                            ),
                        ),
                        published = listOf(PublishedManifest("order", ORDER_TOPIC, includeState = false)),
                    ),
                ),
                defs = mapOf(
                    "sales.order" to mapOf("type" to "object", CLASS_KEYWORD to "sales.Order"),
                    "sales.order.Shipped" to mapOf("type" to "object", CLASS_KEYWORD to shippedClass),
                    "sales.order.Noted" to mapOf("type" to "object", CLASS_KEYWORD to Noted::class.java.name),
                ),
            ),
        )
    }

    private fun node(
        revision: Int,
        handler: ProcessorBinding<*>,
        backends: InMemoryBackends = InMemoryBackends(),
        name: String = "node-1",
    ): ServiceNode = ServiceNode(
        NODE_SERVICE,
        name,
        "$name.internal:9090",
        listOf(accountModel(BANK)),
        manifest,
        backends,
        channel,
        options = fastNodeOptions(),
        subscriptions = SubscriptionBindings(mapOf(BANK to listOf(handler))),
        contracts = ContractDirectory(manifest, listOf(sales(revision))),
        topics = SourceTopics(topics, PREFIX),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    private suspend fun started(node: ServiceNode): ServiceNode = node.also {
        it.start()
        it.topicSubscriptions.getValue(TOPIC).awaitStarted()
    }

    /** The commit of `o-1` at [version] holding one `Shipped` at each of [revisions]. */
    private fun record(version: Int, vararg revisions: Int) = orderRecord("o-1", version, withState = false).copyWith(
        events = revisions.map { StateEventPayload(SHIPPED, it, WowJson.mapper.readTree("""{"n":$version}""")) },
    )

    private suspend fun parkedReason(node: ServiceNode): String? =
        node.parked.get(SHIPPING, order("o-1"))?.entry?.reason

    @Test
    fun `producer first, a newer revision should park, then be handled once the contract is raised and it is retried`(): Unit =
        runBlocking {
            val backends = InMemoryBackends()
            val older = started(node(revision = 1, typed(ShippedV1::class.java), backends))
            topics.publish(record(1, 2), topic = TOPIC)
            eventually { parkedReason(older) != null || seen.isNotEmpty() }
            seen.assert().isEmpty()
            parkedReason(older)!!.assert()
                .contains(
                    "'$SHIPPED' is at revision 2 while the contract declares revision 1 retry once the consumer " +
                        "holds the contract of that revision",
                )
            older.stop()

            // The consumer takes the producer's new contract, then the operator retries what parked.
            val newer = started(node(revision = 2, typed(ShippedV2::class.java), backends, name = "node-2"))
            newer.parked.retry(SHIPPING, order("o-1"))
            eventually { seen.isNotEmpty() }
            seen.assert().containsExactly(ShippedV2(1))
            parkedReason(newer).assert().isNull()
        }

    @Test
    fun `consumer first, an older revision should park`(): Unit = runBlocking {
        val newer = started(node(revision = 2, typed(ShippedV2::class.java)))
        // The next commit is at the contract's revision: one aggregate's commits are handled in order, so it is held
        // behind the parked one, and taken only if the older record was passed over.
        topics.publish(record(1, 1), record(2, 2), topic = TOPIC)
        eventually { parkedReason(newer) != null || seen.isNotEmpty() }
        seen.assert().isEmpty()
        parkedReason(newer)!!.assert().contains(OLDER_REASON)
    }

    @Test
    fun `a commit with one event at each revision should fail whole, its handler called for neither`(): Unit = runBlocking {
        val newer = started(node(revision = 2, typed(ShippedV2::class.java)))
        topics.publish(record(1, 2, 1), topic = TOPIC)
        // The handling is attempted, then the aggregate parks: whatever it called is in [seen] by then.
        eventually { parkedReason(newer) != null || seen.isNotEmpty() }
        seen.assert().isEmpty()
        parkedReason(newer)!!.assert().contains(OLDER_REASON)
    }

    @Test
    fun `a handler of another event should pass over a record of this one at any revision, as before`(): Unit =
        runBlocking {
            val newer = started(node(revision = 2, typed(Noted::class.java)))
            val noted = orderRecord("o-1", 2, withState = false).copyWith(
                events = listOf(StateEventPayload("sales.order.Noted", 1, WowJson.mapper.readTree("""{"n":2}"""))),
            )
            topics.publish(record(1, 1), noted, topic = TOPIC)
            // The second commit is taken only once the first is passed over: one aggregate's commits are in order.
            eventually { seen.isNotEmpty() }
            seen.assert().containsExactly(Noted(2))
            parkedReason(newer).assert().isNull()
        }

    @Test
    fun `a handler of the whole stream should take every revision`(): Unit = runBlocking {
        val newer = started(node(revision = 2, whole))
        topics.publish(record(1, 1), record(2, 2), topic = TOPIC)
        eventually { seen.size == 2 }
        seen.assert().containsExactly(PublishedEvent.of(SHIPPED, 1, """{"n":1}"""), ShippedV2(2))
        parkedReason(newer).assert().isNull()
    }

    private companion object {
        const val BANK = "bank"
        const val PREFIX = "test."
        const val TOPIC = PREFIX + ORDER_TOPIC
        const val SHIPPED = "sales.order.Shipped"
        val SHIPPING = SubscriptionId(BANK, "Shipping.onShipped")

        /** What an operator is told of a record older than the contract, whose class carries no upgrade from it. */
        const val OLDER_REASON = "'$SHIPPED' is at revision 1 while the contract declares revision 2 whose class reads " +
            "from revision 2 take a contract whose class carries an upgrade from it then retry or skip the entry or " +
            "read it with a handler of the whole stream"
    }
}
