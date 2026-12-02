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

package me.ahoo.wow.viewstore.server

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.kafka.KafkaOptions
import me.ahoo.wow.kafka.KafkaPartitionedSource
import me.ahoo.wow.kafka.KafkaTopicProducer
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.command.CommandSender
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.transport.Envelope
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.tck.containers.WowContainers
import me.ahoo.wow.test.server.eventually
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.domain.ViewStoreRejections
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.NewTopic
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * The view store in its `kafka` profile, on a broker in a container, as another context's saga reaches it: the saga
 * derives a command from one of its commits and writes it to `wow.view-store.commands`, which the view store's command
 * intake executes, for the commit's owner and in its application; a rejection comes back to the saga as a receipt on
 * the saga context's own `wow.<context>.receipts`.
 */
@OptIn(InternalWowApi::class) // writes the commands to the view store's topic as another context's node does
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ViewStoreKafkaTest {
    private val kafka = WowContainers.kafka

    init {
        // The saga's context owns its receipts topic, which its own node creates.
        Admin.create(mapOf<String, Any>(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers)).use {
            it.createTopics(listOf(NewTopic(RECEIPTS, 1, 1))).all().get()
        }
    }

    private val store = startViewStore(
        "wow.kafka.bootstrap-servers" to kafka.bootstrapServers,
        "wow.log.partitions" to 2,
        // A development profile beside it, so that the test reads the views back as their owner over HTTP.
        profiles = listOf("kafka", "dev"),
    )

    private val options = KafkaOptions(kafka.bootstrapServers)
    private val producer = KafkaTopicProducer.create(options)
    private val source = KafkaPartitionedSource.create(options)

    /** The command sender of the saga's node, which knows the view store from its contract. */
    private val sender = CommandSender(
        ContractDirectory.of(store.server.bean<Manifest>()),
        SourceTopics.of(source, producer = producer),
    )

    @AfterAll
    fun close() {
        store.close()
        producer.close()
        source.close()
    }

    @Test
    fun `a command another context's saga sends should be executed for its commit's owner, in its application`() {
        val definition = "orders-${UUID.randomUUID()}"
        val command = derived(definition, mapOf(RequestFacts.APP_ID to Who.APP))

        runBlocking { sender.send(command) }

        eventually("the view the derived command creates") { views(ALICE, definition).isNotEmpty() }
        val view = views(ALICE, definition).single()
        view["aggregateId"].asString().assert().isEqualTo(command.ref.id)
        view["ownerId"].asString().assert().isEqualTo(ALICE_ID)
        view["state"]["title"].asString().assert().isEqualTo("Late orders")
        views(ALICE.inApp("other-console"), definition).assert().isEmpty()
        views(Who.user("bob"), definition).assert().isEmpty()
    }

    @Test
    fun `a command the view store rejects should come back to the saga as its receipt`() {
        val definition = "orders-${UUID.randomUUID()}"
        // Derived from a commit that carried no application: the view store keeps nothing outside one.
        val command = derived(definition, headers = emptyMap())

        runBlocking { sender.send(command) }

        var receipt: Envelope? = null
        eventually("the receipt of the rejection") {
            receipt = receipts().firstOrNull { it.id == command.id }
            receipt != null
        }
        receipt!!.payload["error"]["code"].asString().assert().isEqualTo(ViewStoreRejections.APP_REQUIRED)
        views(ALICE, definition).assert().isEmpty()
    }

    /**
     * `CreateView` of [definition], as the saga `OrderViews.onLate` of the context `orders` derives it from alice's
     * commit: her scope and operator, the request facts that propagate ([headers]), its causation, and where to reply.
     */
    private fun derived(definition: String, headers: Map<String, String>): CommandWire {
        val ref = AggregateType(ViewStoreContext.NAME, "view").ref(Caller.DEFAULT_TENANT, UUID.randomUUID().toString())
        val commit = AggregateType(SAGA_CONTEXT, "order").ref(Caller.DEFAULT_TENANT, "o-${UUID.randomUUID()}")
        return CommandWire.of(
            type = "${ref.type}.CreateView",
            id = UUID.randomUUID().toString(),
            requestId = "${commit.id}@1",
            ref = ref,
            body = WowJson.mapper.readTree(
                """{"definitionId":"$definition","title":"Late orders","config":{"kind":"record","columns":["id"]}}""",
            ),
            scope = Scope(ownerId = ALICE_ID),
            headers = headers,
            causation = Causation(correlationId = commit.id, causationId = commit.id),
            operator = Operator.of(ALICE_ID, Caller.DEFAULT_TENANT),
            replyTo = ReplyTo(SAGA_CONTEXT, "OrderViews.onLate", commit, 1),
        )
    }

    /** The receipts on the saga context's topic. */
    private fun receipts(): List<Envelope> = runBlocking {
        val end = source.offsets(RECEIPTS, 0).end
        source.read(RECEIPTS, 0, 0, end).toList().map { EnvelopeCodec.decode(it.value) }
    }

    /** The views of [definition] [who] lists. */
    private fun views(who: Who, definition: String) = store.post(
        "/view-store/view/snapshot/query",
        """{"kind":"list","filter":{"op":"eq","field":"state.definitionId","value":"$definition"}}""",
        who,
    ).assertOk().json.values().toList()

    private companion object {
        const val ALICE_ID = "alice"
        val ALICE = Who.user(ALICE_ID)

        /** The context of the saga that sends the view store its commands. */
        const val SAGA_CONTEXT = "orders"
        const val RECEIPTS = "wow.$SAGA_CONTEXT.receipts"
    }
}
